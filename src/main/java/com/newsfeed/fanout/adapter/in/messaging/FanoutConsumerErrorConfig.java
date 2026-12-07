package com.newsfeed.fanout.adapter.in.messaging;

import com.newsfeed.common.cache.CacheUnavailableException;
import com.newsfeed.common.messaging.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import tools.jackson.core.JacksonException;

/**
 * 팬아웃 처리 실패 정책. 기본 오류 처리기는 지체 없이 10번 재시도한 뒤 로그만 남기고 다음 메시지로
 * 넘어간다 — Redis가 몇 초 흔들리면 그 사이 발행된 글이 팔로워 피드에 영영 들어가지 않는다.
 *
 * <ul>
 *   <li>일시 장애: 지수 백오프로 재시도해 장애가 지나가길 기다린다 (0.5s → 1s → 2s → 4s → 5s).</li>
 *   <li>재시도로 해결되지 않으면 원본 토픽의 DLT({topic}.DLT)로 옮긴다. 원본 메시지와 예외 정보가 헤더에 남으므로
 *       원인을 고친 뒤 관리 포트의 /actuator/deadletters로 다시 흘려보낸다 — 조용히 버리지 않는다
 *       (common.messaging.deadletter.DeadLetterReplayer).</li>
 *   <li>역직렬화 실패는 재시도해도 결과가 같으니 바로 DLT로 보낸다.</li>
 * </ul>
 */
@Configuration
public class FanoutConsumerErrorConfig {

    public static final String POST_CREATED_DLT = Topics.deadLetterOf(Topics.POST_CREATED);

    @Bean
    DefaultErrorHandler fanoutErrorHandler(KafkaTemplate<String, String> kafkaTemplate, FanoutInfraRetryProperties infraRetry,
                                           MeterRegistry meterRegistry) {
        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, e) -> new TopicPartition(Topics.deadLetterOf(record.topic()), record.partition()));
        // 이 처리기는 모든 리스너가 함께 쓴다. DLT는 원본 토픽별로 나눈다.
        // DLT에 들어간 메시지 = 팔로워 피드에 빠진 글(post-created) 또는 반영되지 않은 팔로우(follow-changed). 0이 아니면 사람이 봐야 한다
        Counter deadLettered = Counter.builder("newsfeed.fanout.dead.letter")
                .description("재시도로도 처리하지 못해 DLT로 옮긴 팬아웃 메시지 수").register(meterRegistry);
        ConsumerRecordRecoverer recoverer = (record, e) -> {
            deadLetter.accept(record, e);
            deadLettered.increment();
        };
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(5);
        backOff.setInitialInterval(500);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(5_000);
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(JacksonException.class);
        // 피드 캐시(Redis) 장애는 메시지의 문제가 아니다. 12.5초 만에 DLT로 보내면 장애 구간에 쓴 글이
        // 모두 DLT에 쌓이고 피드에서 빠진다 — 복구될 때까지 간격을 늘려 가며 계속 기다린다. 이 파티션의
        // 다음 메시지들도 함께 기다리지만, 어차피 같은 이유로 실패할 메시지들이다.
        handler.setBackOffFunction((record, e) -> causedBy(e, CacheUnavailableException.class)
                ? infrastructureBackOff(infraRetry) : null);
        return handler;
    }

    private static BackOff infrastructureBackOff(FanoutInfraRetryProperties infraRetry) {
        ExponentialBackOff backOff = new ExponentialBackOff(infraRetry.initialInterval().toMillis(), 2.0);
        backOff.setMaxInterval(infraRetry.maxInterval().toMillis()); // max.poll.interval.ms(5분)보다 충분히 짧게
        return backOff; // 횟수 제한 없음
    }

    private static boolean causedBy(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    @Bean
    NewTopic followChangedDeadLetterTopic() {
        return TopicBuilder.name(Topics.deadLetterOf(Topics.FOLLOW_CHANGED)).partitions(3).replicas(1).build();
    }

    /** DLT는 원본과 같은 파티션 번호로 보내므로 파티션 수를 맞춘다. */
    @Bean
    NewTopic postCreatedDeadLetterTopic() {
        return TopicBuilder.name(POST_CREATED_DLT).partitions(3).replicas(1).build();
    }
}

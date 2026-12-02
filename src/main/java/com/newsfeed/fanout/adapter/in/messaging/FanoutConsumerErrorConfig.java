package com.newsfeed.fanout.adapter.in.messaging;

import com.newsfeed.common.messaging.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries;
import tools.jackson.core.JacksonException;

/**
 * 팬아웃 처리 실패 정책. 기본 오류 처리기는 지체 없이 10번 재시도한 뒤 로그만 남기고 다음 메시지로
 * 넘어간다 — Redis가 몇 초 흔들리면 그 사이 발행된 글이 팔로워 피드에 영영 들어가지 않는다.
 *
 * <ul>
 *   <li>일시 장애: 지수 백오프로 재시도해 장애가 지나가길 기다린다 (0.5s → 1s → 2s → 4s → 5s).</li>
 *   <li>재시도로 해결되지 않으면 post-created.DLT로 옮긴다. 원본 메시지와 예외 정보가 헤더에 남으므로
 *       원인을 고친 뒤 다시 흘려보낼 수 있다 — 조용히 버리지 않는다.</li>
 *   <li>역직렬화 실패는 재시도해도 결과가 같으니 바로 DLT로 보낸다.</li>
 * </ul>
 */
@Configuration
public class FanoutConsumerErrorConfig {

    public static final String POST_CREATED_DLT = Topics.POST_CREATED + ".DLT";

    @Bean
    DefaultErrorHandler fanoutErrorHandler(KafkaTemplate<String, String> kafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, e) -> new TopicPartition(POST_CREATED_DLT, record.partition()));
        ExponentialBackOffWithMaxRetries backOff = new ExponentialBackOffWithMaxRetries(5);
        backOff.setInitialInterval(500);
        backOff.setMultiplier(2.0);
        backOff.setMaxInterval(5_000);
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(JacksonException.class);
        return handler;
    }

    /** DLT는 원본과 같은 파티션 번호로 보내므로 파티션 수를 맞춘다. */
    @Bean
    NewTopic postCreatedDeadLetterTopic() {
        return TopicBuilder.name(POST_CREATED_DLT).partitions(3).replicas(1).build();
    }
}

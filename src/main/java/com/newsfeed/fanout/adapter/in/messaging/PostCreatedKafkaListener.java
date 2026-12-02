package com.newsfeed.fanout.adapter.in.messaging;

import com.newsfeed.common.messaging.Topics;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;

/**
 * 팬아웃 워커의 진입점. 역직렬화 실패나 유스케이스 예외가 던져지면 Spring Kafka의 기본
 * 오류 처리기가 재시도 후 로그를 남기고 넘어간다(at-least-once, 무한 재시도는 아님).
 * 실제 팬아웃 로직은 {@link ProcessPostCreatedUseCase}에 위임해, 이 클래스는 역직렬화만 한다.
 */
@Component
class PostCreatedKafkaListener {

    private static final Logger log = LoggerFactory.getLogger(PostCreatedKafkaListener.class);

    private final ProcessPostCreatedUseCase useCase;
    private final ObjectMapper objectMapper;
    private final Timer eventDelay;

    PostCreatedKafkaListener(ProcessPostCreatedUseCase useCase, ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.useCase = useCase;
        this.objectMapper = objectMapper;
        // 글 작성 시각부터 팬아웃 처리 완료까지 — outbox 대기, Kafka 전달, 재시도 대기를 모두 포함한
        // "글이 팔로워 피드에 들어가기까지" 걸린 시간. 사용자가 체감하는 전파 지연에 가장 가깝다.
        this.eventDelay = Timer.builder("newsfeed.fanout.event.delay")
                .description("글 작성부터 팬아웃 처리 완료까지 걸린 시간")
                .register(meterRegistry);
    }

    @KafkaListener(topics = Topics.POST_CREATED, groupId = "${spring.kafka.consumer.group-id}")
    void onMessage(String payload) {
        PostCreatedMessage message = objectMapper.readValue(payload, PostCreatedMessage.class);
        log.debug("post-created 수신: postId={}, authorId={}", message.postId(), message.authorId());
        Instant createdAt = Instant.ofEpochMilli(message.createdAt());
        useCase.handle(message.postId(), message.authorId(), createdAt);
        eventDelay.record(Duration.between(createdAt, Instant.now()));
    }
}

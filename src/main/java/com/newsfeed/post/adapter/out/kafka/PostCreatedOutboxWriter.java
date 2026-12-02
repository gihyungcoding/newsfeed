package com.newsfeed.post.adapter.out.kafka;

import com.newsfeed.common.messaging.Topics;
import com.newsfeed.common.outbox.OutboxAppender;
import com.newsfeed.post.domain.event.PostCreatedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

/**
 * post-created 이벤트를 포스트 INSERT와 같은 트랜잭션에서 outbox에 기록한다 (팬아웃 트리거).
 * Kafka 발행은 OutboxRelay가 커밋 이후에 따로 한다.
 *
 * <p>예전에는 커밋 후(AFTER_COMMIT) 요청 스레드에서 Kafka로 직접 보냈다. 브로커가 내려가 있으면
 * 요청이 프로듀서 메타데이터 대기로 최대 1분 넘게 멈췄고, 결국 실패한 이벤트는 로그도 없이
 * 사라졌다 — 글은 저장됐지만 어떤 팔로워 피드에도 들어가지 않았다 (docs/case-studies/05).
 *
 * <p>BEFORE_COMMIT이라 기록이 실패하면 포스트 저장도 함께 롤백된다. "글은 있는데 이벤트는 없는"
 * 상태가 생기지 않는다. 직렬화 실패도 같은 이유로 삼키지 않고 던진다.
 */
@Component
class PostCreatedOutboxWriter {

    private final OutboxAppender outboxAppender;
    private final ObjectMapper objectMapper;

    PostCreatedOutboxWriter(OutboxAppender outboxAppender, ObjectMapper objectMapper) {
        this.outboxAppender = outboxAppender;
        this.objectMapper = objectMapper;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void on(PostCreatedEvent event) {
        String payload = objectMapper.writeValueAsString(
                new PostCreatedMessage(event.postId(), event.authorId(), event.createdAt().toEpochMilli()));
        // 키를 authorId로 잡아 같은 작성자의 이벤트가 같은 파티션에 순서대로 쌓이게 한다
        outboxAppender.append(Topics.POST_CREATED, String.valueOf(event.authorId()), payload);
    }
}

package com.newsfeed.user.adapter.out.kafka;

import com.newsfeed.common.messaging.Topics;
import com.newsfeed.common.outbox.OutboxAppender;
import com.newsfeed.user.domain.event.UserFollowedEvent;
import com.newsfeed.user.domain.event.UserUnfollowedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;

/**
 * 팔로우 변경을 같은 트랜잭션에서 outbox에 기록한다. feed가 user를 이미 참조하므로, user가 feed를 직접
 * 호출하면 순환 의존이 된다 — 토픽으로만 알린다 (docs/case-studies/10).
 */
@Component
class FollowChangedOutboxWriter {

    private final OutboxAppender outboxAppender;
    private final ObjectMapper objectMapper;

    FollowChangedOutboxWriter(OutboxAppender outboxAppender, ObjectMapper objectMapper) {
        this.outboxAppender = outboxAppender;
        this.objectMapper = objectMapper;
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void on(UserFollowedEvent event) {
        append(new FollowChangedMessage(event.followerId(), event.followeeId(), true));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    void on(UserUnfollowedEvent event) {
        append(new FollowChangedMessage(event.followerId(), event.followeeId(), false));
    }

    private void append(FollowChangedMessage message) {
        outboxAppender.append(Topics.FOLLOW_CHANGED, String.valueOf(message.followerId()),
                objectMapper.writeValueAsString(message));
    }
}

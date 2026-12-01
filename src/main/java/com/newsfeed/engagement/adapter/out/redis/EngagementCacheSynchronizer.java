package com.newsfeed.engagement.adapter.out.redis;

import com.newsfeed.engagement.application.port.out.PostRepliesCachePort;
import com.newsfeed.engagement.domain.event.ReplyCreatedEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 좋아요/답글 트랜잭션이 커밋된 후에만 post-replies 캐시를 갱신한다 (user 컨텍스트의
 * FollowCacheSynchronizer, post 컨텍스트의 PostCacheSynchronizer와 같은 이유).
 */
@Component
class EngagementCacheSynchronizer {

    private final PostRepliesCachePort postRepliesCache;

    EngagementCacheSynchronizer(PostRepliesCachePort postRepliesCache) {
        this.postRepliesCache = postRepliesCache;
    }

    @TransactionalEventListener
    void on(ReplyCreatedEvent event) {
        postRepliesCache.pushIfPresent(event.postId(), event.replyId(), event.createdAt().toEpochMilli());
    }
}

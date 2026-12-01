package com.newsfeed.engagement.adapter.out.redis;

import com.newsfeed.common.cache.CollectionCacheScripts;
import com.newsfeed.common.cache.CollectionCacheScripts.ScoredMember;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.engagement.application.port.out.PostRepliesCachePort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** post 컨텍스트의 AuthorPostsRedisCacheAdapter와 같은 패턴 (상한 {@link #CAPACITY}, TTL 1시간+지터). */
@Component
class PostRepliesRedisCacheAdapter implements PostRepliesCachePort {

    private static final Duration BASE_TTL = Duration.ofHours(1);

    private final StringRedisTemplate redisTemplate;

    PostRepliesRedisCacheAdapter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void pushIfPresent(long postId, long replyId, long createdAtEpochMillis) {
        CollectionCacheScripts.zsetAddIfPresent(redisTemplate, List.of(RedisKeys.postReplies(postId)),
                SortableMember.encode(replyId), createdAtEpochMillis, CAPACITY, JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public void fillIfAbsent(long postId, List<Entry> entries) {
        CollectionCacheScripts.zsetFillIfAbsent(redisTemplate, RedisKeys.postReplies(postId),
                entries.stream().map(e -> new ScoredMember(SortableMember.encode(e.replyId()), e.createdAtEpochMillis())).toList(),
                CAPACITY, JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public List<Long> recentReplyIds(long postId, int limit) {
        Set<String> members = redisTemplate.opsForZSet().reverseRange(RedisKeys.postReplies(postId), 0, limit - 1);
        if (members == null) {
            return List.of();
        }
        return members.stream().map(SortableMember::decode).toList();
    }
}

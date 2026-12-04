package com.newsfeed.engagement.adapter.out.redis;

import com.newsfeed.common.cache.CollectionCacheScripts;
import com.newsfeed.common.cache.CollectionCacheScripts.ScoredMember;
import com.newsfeed.common.cache.CollectionCacheScripts.Target;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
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
    private final RedisGuard guard;

    PostRepliesRedisCacheAdapter(StringRedisTemplate redisTemplate, RedisGuard guard) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
    }

    @Override
    public void pushIfPresent(long postId, long replyId, long createdAtEpochMillis) {
        guard.update(() -> pushIfPresentDirect(postId, replyId, createdAtEpochMillis), List.of(RedisKeys.postReplies(postId)));
    }

    private void pushIfPresentDirect(long postId, long replyId, long createdAtEpochMillis) {
        CollectionCacheScripts.zsetAddIfPresentOrSignal(redisTemplate, List.of(target(postId)),
                SortableMember.encode(replyId), createdAtEpochMillis, CAPACITY, JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public String beginFill(long postId) {
        return guard.read(() -> CollectionCacheScripts.beginFill(redisTemplate, RedisKeys.postRepliesToken(postId)), null);
    }

    @Override
    public void fillIfAbsent(long postId, String token, List<Entry> entries) {
        if (token == null) {
            return;
        }
        guard.fill(() -> fillIfAbsentDirect(postId, token, entries));
    }

    private void fillIfAbsentDirect(long postId, String token, List<Entry> entries) {
        CollectionCacheScripts.zsetFillIfAbsentAndUnchanged(redisTemplate, target(postId), token,
                entries.stream().map(e -> new ScoredMember(SortableMember.encode(e.replyId()), e.createdAtEpochMillis())).toList(),
                CAPACITY, JitteredTtl.of(BASE_TTL, 0.1));
    }

    private static Target target(long postId) {
        return new Target(RedisKeys.postReplies(postId), RedisKeys.postRepliesToken(postId));
    }

    @Override
    public List<Long> recentReplyIds(long postId, int limit) {
        return guard.read(() -> recentReplyIdsDirect(postId, limit), List.of());
    }

    private List<Long> recentReplyIdsDirect(long postId, int limit) {
        Set<String> members = redisTemplate.opsForZSet().reverseRange(RedisKeys.postReplies(postId), 0, limit - 1);
        if (members == null) {
            return List.of();
        }
        return members.stream().map(SortableMember::decode).toList();
    }
}

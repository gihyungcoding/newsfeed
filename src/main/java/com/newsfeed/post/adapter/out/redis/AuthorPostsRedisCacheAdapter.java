package com.newsfeed.post.adapter.out.redis;

import com.newsfeed.common.cache.CollectionCacheScripts;
import com.newsfeed.common.cache.CollectionCacheScripts.ScoredMember;
import com.newsfeed.common.cache.CollectionCacheScripts.Target;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/** 작성자별 최근 포스트 캐시 (author-posts:{authorId}, Sorted Set). 상한 {@link #CAPACITY}개. */
@Component
class AuthorPostsRedisCacheAdapter implements AuthorPostsCachePort {

    private static final Duration BASE_TTL = Duration.ofHours(1);

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;

    AuthorPostsRedisCacheAdapter(StringRedisTemplate redisTemplate, RedisGuard guard) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
    }

    @Override
    public void pushIfPresent(long authorId, long postId, long createdAtEpochMillis) {
        guard.update(() -> pushIfPresentDirect(authorId, postId, createdAtEpochMillis), List.of(RedisKeys.authorPosts(authorId)));
    }

    private void pushIfPresentDirect(long authorId, long postId, long createdAtEpochMillis) {
        CollectionCacheScripts.zsetAddIfPresentOrSignal(redisTemplate, List.of(target(authorId)),
                SortableMember.encode(postId), createdAtEpochMillis, CAPACITY, JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public String beginFill(long authorId) {
        return guard.read(() -> CollectionCacheScripts.beginFill(redisTemplate, RedisKeys.authorPostsToken(authorId)), null);
    }

    @Override
    public void fillIfAbsent(long authorId, String token, List<Entry> entries) {
        if (token == null) {
            return; // 재구성을 시작하지 못했다 — 건너뛴 추가를 알 수 없으니 채우지 않는다
        }
        guard.fill(() -> fillIfAbsentDirect(authorId, token, entries));
    }

    private void fillIfAbsentDirect(long authorId, String token, List<Entry> entries) {
        CollectionCacheScripts.zsetFillIfAbsentAndUnchanged(redisTemplate, target(authorId), token,
                entries.stream().map(e -> new ScoredMember(SortableMember.encode(e.postId()), e.createdAtEpochMillis())).toList(),
                CAPACITY, JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public List<Entry> recentEntries(long authorId, int limit) {
        return guard.read(() -> recentEntriesDirect(authorId, limit), List.of());
    }

    private List<Entry> recentEntriesDirect(long authorId, int limit) {
        // rank 기준 상위 limit개(= score, 즉 작성시각이 가장 큰 쪽). score(작성시각)를 함께 돌려줘서
        // 호출자가 본문을 읽지 않고도 정렬·병합할 수 있게 한다. 순서는 호출자가 병합 시 다시 정렬한다.
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redisTemplate.opsForZSet().reverseRangeWithScores(RedisKeys.authorPosts(authorId), 0, limit - 1);
        if (tuples == null) {
            return List.of();
        }
        return tuples.stream()
                .map(t -> new Entry(SortableMember.decode(t.getValue()), t.getScore().longValue()))
                .toList();
    }

    private static Target target(long authorId) {
        return new Target(RedisKeys.authorPosts(authorId), RedisKeys.authorPostsToken(authorId));
    }

    @Override
    public void remove(long authorId, long postId) {
        String key = RedisKeys.authorPosts(authorId);
        guard.update(() -> redisTemplate.opsForZSet().remove(key, SortableMember.encode(postId)), List.of(key));
    }
}

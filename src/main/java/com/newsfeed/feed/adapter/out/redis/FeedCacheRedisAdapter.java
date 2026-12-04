package com.newsfeed.feed.adapter.out.redis;

import com.newsfeed.common.cache.CollectionCacheScripts;
import com.newsfeed.common.cache.CollectionCacheScripts.ScoredMember;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.feed.FeedCacheProperties;
import com.newsfeed.feed.application.port.out.FeedCachePort;
import com.newsfeed.feed.domain.PushedPost;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * feed:{userId} 캐시. score = 작성시각(epoch millis), member = SortableMember(postId).
 *
 * <p>정렬은 (score desc, postId desc)이다. Redis는 score가 같으면 멤버를 사전순으로 정렬하는데,
 * 멤버를 19자리로 0을 채워 두었으므로 사전순 = postId 숫자순이다. 즉 Redis의 역순 조회 결과가
 * 그대로 커서의 정렬 규칙과 일치한다.
 *
 * <p>커서 다음 페이지는 "score &lt;= 커서 시각"으로 <b>경계 밀리초를 포함해</b> 가져온 뒤,
 * 같은 밀리초 중 이미 본 항목(postId &gt;= 커서 id)을 걸러낸다. 걸러질 수 있는 항목은 경계 밀리초의
 * 동점뿐이므로 ZCOUNT로 그 수만큼 더 가져오면 size개를 보장한다. 경계를 Redis의 double 범위
 * 조건으로 표현하지 않으므로, 예전에 쓰던 "커서 - 0.5" 같은 부동소수점 우회가 필요 없다.
 */
@Component
class FeedCacheRedisAdapter implements FeedCachePort {

    private static final Comparator<PushedPost> NEWEST_FIRST =
            Comparator.comparingLong(PushedPost::createdAtEpochMillis).thenComparingLong(PushedPost::postId).reversed();

    /**
     * 토큰은 진행 중인 재구성(수 초)보다 오래 살기만 하면 된다. 재구성 도중에 만료되면 채우기가 실패하고
     * 다시 시도할 뿐이다. 재구성한 사용자마다 1시간 동안 키 하나가 남는다.
     */
    private static final Duration TOKEN_TTL = Duration.ofHours(1);

    /** KEYS: 피드, 토큰 / ARGV: 새 토큰, TTL(ms). 매번 새 난수라, 만료 뒤 같은 값이 다시 나오는 일이 없다. */
    private static final RedisScript<Long> INVALIDATE = RedisScript.of("""
            redis.call('SET', KEYS[2], ARGV[1], 'PX', ARGV[2])
            return redis.call('DEL', KEYS[1])
            """, Long.class);

    /** KEYS: 토큰 / ARGV: 새 토큰, TTL(ms). 있으면 그대로, 없으면 만들어서 돌려준다. */
    private static final RedisScript<String> BEGIN_REBUILD = RedisScript.of("""
            local token = redis.call('GET', KEYS[1])
            if token then return token end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return ARGV[1]
            """, String.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;
    private final FeedCacheProperties feedCacheProperties;

    FeedCacheRedisAdapter(StringRedisTemplate redisTemplate, RedisGuard guard, FeedCacheProperties feedCacheProperties) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
        this.feedCacheProperties = feedCacheProperties;
    }

    @Override
    public List<PushedPost> readPushed(long userId, Cursor cursor, int size) {
        return guard.require(() -> readPushedDirect(userId, cursor, size));
    }

    private List<PushedPost> readPushedDirect(long userId, Cursor cursor, int size) {
        String key = RedisKeys.feed(userId);
        ZSetOperations<String, String> zset = redisTemplate.opsForZSet();
        Set<ZSetOperations.TypedTuple<String>> tuples;
        if (cursor == null) {
            tuples = zset.reverseRangeByScoreWithScores(key, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, 0, size);
        } else {
            double boundary = cursor.createdAtEpochMillis();
            Long ties = zset.count(key, boundary, boundary);
            long fetch = size + (ties == null ? 0 : ties);
            tuples = zset.reverseRangeByScoreWithScores(key, Double.NEGATIVE_INFINITY, boundary, 0, fetch);
        }
        if (tuples == null) {
            return List.of();
        }
        return tuples.stream()
                .map(t -> new PushedPost(SortableMember.decode(t.getValue()), t.getScore().longValue()))
                .filter(p -> cursor == null || cursor.isFollowedBy(p.createdAtEpochMillis(), p.postId()))
                .sorted(NEWEST_FIRST) // Set의 반환 순서에 기대지 않는다 (방어적 정확성)
                .limit(size)
                .toList();
    }

    @Override
    public boolean exists(long userId) {
        return guard.require(() -> existsDirect(userId));
    }

    private boolean existsDirect(long userId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(RedisKeys.feed(userId)));
    }

    @Override
    public String beginRebuild(long userId) {
        return guard.require(() -> redisTemplate.execute(BEGIN_REBUILD, List.of(RedisKeys.feedToken(userId)),
                UUID.randomUUID().toString(), String.valueOf(TOKEN_TTL.toMillis())));
    }

    @Override
    public boolean fillIfAbsent(long userId, String token, List<PushedPost> entries) {
        // 채우지 못한 것(Redis 장애)은 낡은 것과 다르다 — 기존처럼 다음 조회가 다시 채운다
        return guard.read(() -> fillDirect(userId, token, entries), true);
    }

    private boolean fillDirect(long userId, String token, List<PushedPost> entries) {
        return CollectionCacheScripts.zsetFillIfAbsentAndUnchanged(redisTemplate,
                RedisKeys.feed(userId), RedisKeys.feedToken(userId), token,
                entries.stream().map(e -> new ScoredMember(SortableMember.encode(e.postId()), e.createdAtEpochMillis())).toList(),
                feedCacheProperties.maxSize(),
                JitteredTtl.of(Duration.ofDays(feedCacheProperties.cacheTtlDays()), 0.1));
    }

    @Override
    public void invalidate(long userId) {
        guard.require(() -> redisTemplate.execute(INVALIDATE,
                List.of(RedisKeys.feed(userId), RedisKeys.feedToken(userId)),
                UUID.randomUUID().toString(), String.valueOf(TOKEN_TTL.toMillis())));
    }
}

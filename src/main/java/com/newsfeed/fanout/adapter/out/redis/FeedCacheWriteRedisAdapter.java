package com.newsfeed.fanout.adapter.out.redis;

import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.fanout.application.port.out.FeedCacheWritePort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 팔로워 배치 전체를 Lua 스크립트 한 번으로 처리한다 — 팔로워 1,000명이어도 Redis 왕복은 1번이다.
 *
 * <p><b>이미 존재하는 피드에만 추가한다.</b> 피드 캐시가 만료된(장기 미접속) 팔로워에게 push하면
 * 새 글 1건짜리 피드가 생기고, 그 사용자의 다음 조회는 그것을 완전한 피드로 믿어 나머지를 잃는다.
 * 피드가 없는 사용자는 다음 조회 때 feed 컨텍스트가 DB에서 재구성하며, 그 재구성에 이 글도 포함된다.
 * 부수 효과로, 팬아웃 쓰기가 최근에 피드를 본 사용자에게만 일어나 비활성 사용자 몫의 쓰기·메모리가 사라진다.
 *
 * <p><b>건너뛴 push는 토큰으로 알린다.</b> "재구성에 이 글도 포함된다"는 재구성이 이 글의 커밋 뒤에 DB를
 * 읽을 때만 맞다. 재구성이 DB를 읽은 뒤 채우기 전에 이 push가 지나가면 글이 어디에도 들어가지 않는다.
 * 그래서 피드는 없지만 토큰이 있는(재구성 중이거나 최근에 무효화된) 팔로워는 토큰을 바꾼다. 그러면 진행 중인
 * 재구성은 채우기에 실패하고, 다시 DB를 읽어 이 글까지 담는다. 토큰이 없는 팔로워에게는 아무 키도 만들지 않는다.
 */
@Component
class FeedCacheWriteRedisAdapter implements FeedCacheWritePort {

    /**
     * KEYS: 피드1, 토큰1, 피드2, 토큰2, ... / ARGV: score, member, 상한, TTL(ms), 새 토큰.
     * 토큰은 TTL을 그대로 두고 값만 바꾼다(KEEPTTL). 같은 배치는 같은 새 토큰을 쓰지만, 어차피 사용자마다 이전 값과 다르다.
     */
    private static final RedisScript<Long> PUSH_OR_SIGNAL = RedisScript.of("""
            local added = 0
            for i = 1, #KEYS, 2 do
              if redis.call('EXISTS', KEYS[i]) == 1 then
                redis.call('ZADD', KEYS[i], ARGV[1], ARGV[2])
                redis.call('ZREMRANGEBYRANK', KEYS[i], 0, -(tonumber(ARGV[3]) + 1))
                redis.call('PEXPIRE', KEYS[i], ARGV[4])
                added = added + 1
              elseif redis.call('EXISTS', KEYS[i + 1]) == 1 then
                redis.call('SET', KEYS[i + 1], ARGV[5], 'KEEPTTL')
              end
            end
            return added
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;
    private final FeedCacheProperties feedCacheProperties;

    FeedCacheWriteRedisAdapter(StringRedisTemplate redisTemplate, RedisGuard guard, FeedCacheProperties feedCacheProperties) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
        this.feedCacheProperties = feedCacheProperties;
    }

    @Override
    public void pushToFeeds(List<Long> followerIds, long postId, long createdAtEpochMillis) {
        guard.require(() -> {
            pushToFeedsDirect(followerIds, postId, createdAtEpochMillis);
            return null;
        });
    }

    private void pushToFeedsDirect(List<Long> followerIds, long postId, long createdAtEpochMillis) {
        if (followerIds.isEmpty()) {
            return;
        }
        // 피드와 토큰을 한 스크립트에서 다루므로 Redis Cluster에서는 같은 슬롯이어야 한다(hash tag 필요)
        List<String> keys = new ArrayList<>(followerIds.size() * 2);
        for (long followerId : followerIds) {
            keys.add(RedisKeys.feed(followerId));
            keys.add(RedisKeys.feedToken(followerId));
        }
        Duration ttl = JitteredTtl.of(Duration.ofDays(feedCacheProperties.cacheTtlDays()), 0.1);
        redisTemplate.execute(PUSH_OR_SIGNAL, keys,
                String.valueOf(createdAtEpochMillis), SortableMember.encode(postId),
                String.valueOf(feedCacheProperties.maxSize()), String.valueOf(ttl.toMillis()),
                UUID.randomUUID().toString());
    }
}

package com.newsfeed.common.cache;

import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 여러 Hash 키를 파이프라인 하나로 읽고 쓴다. 피드 한 페이지(20건)의 본문·횟수·작성자를 건별로
 * 조회하면 왕복이 수십 번 생기므로, 같은 종류의 조회는 한 번의 왕복으로 묶는다.
 *
 * <p>커넥션을 직접 다루는 RedisCallback 대신 SessionCallback + 템플릿 API를 쓴다 — 관측 계측이
 * 커넥션을 프록시로 감싸면 커넥션 캐스팅이 깨진 적이 있다 (팬아웃 배치 쓰기 구현 때 겪은 문제).
 */
public final class HashBatch {

    private HashBatch() {
    }

    /** keys와 같은 순서로 각 Hash의 전체 필드를 반환한다. 키가 없으면 빈 Map. */
    @SuppressWarnings("unchecked")
    public static List<Map<Object, Object>> getAll(StringRedisTemplate redisTemplate, List<String> keys) {
        if (keys.isEmpty()) {
            return List.of();
        }
        List<Object> results = redisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            public Object execute(RedisOperations operations) {
                for (String key : keys) {
                    operations.opsForHash().entries(key);
                }
                return null;
            }
        });
        return results.stream().map(result -> (Map<Object, Object>) result).toList();
    }

    /** 각 키에 필드를 쓰고 TTL을 건다. TTL은 키마다 새로 뽑아 지터가 서로 다르게 한다. */
    public static void putAll(StringRedisTemplate redisTemplate, Map<String, Map<String, String>> entries,
                              Supplier<Duration> ttl) {
        if (entries.isEmpty()) {
            return;
        }
        redisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public Object execute(RedisOperations operations) {
                entries.forEach((key, fields) -> {
                    operations.opsForHash().putAll(key, fields);
                    operations.expire(key, ttl.get());
                });
                return null;
            }
        });
    }
}

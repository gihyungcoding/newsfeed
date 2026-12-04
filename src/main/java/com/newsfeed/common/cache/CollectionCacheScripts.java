package com.newsfeed.common.cache;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 컬렉션형 캐시(Sorted Set)의 완전성 규칙을 원자적으로 지키는 Lua 스크립트 모음.
 *
 * <p>규칙: <b>추가는 키가 있을 때만, 채우기는 키가 없을 때만.</b>
 * 컬렉션 캐시는 "있으면 완전한 목록"이어야 읽는 쪽이 믿을 수 있다. 만료된 뒤의 쓰기가 키를
 * 새로 만들면 원소 1개짜리 목록이 생기고, 읽는 쪽은 그것을 완전한 목록으로 믿어 나머지를 잃는다.
 * 카운터 캐시가 "키가 있을 때만 증분"하는 것과 같은 원칙을 컬렉션에 적용한 것이다.
 *
 * <p>존재 확인과 쓰기 사이에 만료가 끼어들 수 있으므로 둘을 스크립트 하나로 원자화한다.
 * 여러 키를 받는 스크립트는 Redis Cluster로 전환하면 키들이 같은 슬롯에 있어야 하므로,
 * 그때는 슬롯별로 묶어 호출해야 한다.
 */
public final class CollectionCacheScripts {

    private CollectionCacheScripts() {
    }

    /** KEYS: 대상 키들 / ARGV: score, member, 상한, TTL(ms). 존재하는 키에만 추가하고 추가된 키 수를 반환. */
    private static final RedisScript<Long> ZSET_ADD_IF_PRESENT = RedisScript.of("""
            local added = 0
            for i = 1, #KEYS do
              if redis.call('EXISTS', KEYS[i]) == 1 then
                redis.call('ZADD', KEYS[i], ARGV[1], ARGV[2])
                redis.call('ZREMRANGEBYRANK', KEYS[i], 0, -(tonumber(ARGV[3]) + 1))
                redis.call('PEXPIRE', KEYS[i], ARGV[4])
                added = added + 1
              end
            end
            return added
            """, Long.class);

    /** KEYS: 대상 키 / ARGV: 상한, TTL(ms), score1, member1, score2, member2, ... 키가 없을 때만 통째로 채운다. */
    private static final RedisScript<Long> ZSET_FILL_IF_ABSENT = RedisScript.of("""
            if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            if #ARGV < 4 then return 0 end
            for i = 3, #ARGV, 2 do
              redis.call('ZADD', KEYS[1], ARGV[i], ARGV[i + 1])
            end
            redis.call('ZREMRANGEBYRANK', KEYS[1], 0, -(tonumber(ARGV[1]) + 1))
            redis.call('PEXPIRE', KEYS[1], ARGV[2])
            return 1
            """, Long.class);

    public record ScoredMember(String member, long score) {
    }

    /** 여러 Sorted Set 중 이미 존재하는 것에만 member를 추가한다. 반환값은 실제로 추가된 키 수. */
    public static long zsetAddIfPresent(StringRedisTemplate redisTemplate, List<String> keys,
                                        String member, long score, int capacity, Duration ttl) {
        if (keys.isEmpty()) {
            return 0;
        }
        Long added = redisTemplate.execute(ZSET_ADD_IF_PRESENT, keys,
                String.valueOf(score), member, String.valueOf(capacity), String.valueOf(ttl.toMillis()));
        return added == null ? 0 : added;
    }

    /** Sorted Set이 없을 때만 entries로 채운다(상한 적용). 이미 다른 요청이 채웠다면 덮어쓰지 않는다. */
    public static boolean zsetFillIfAbsent(StringRedisTemplate redisTemplate, String key,
                                           List<ScoredMember> entries, int capacity, Duration ttl) {
        if (entries.isEmpty()) {
            return false;
        }
        List<String> args = new ArrayList<>(2 + entries.size() * 2);
        args.add(String.valueOf(capacity));
        args.add(String.valueOf(ttl.toMillis()));
        for (ScoredMember entry : entries) {
            args.add(String.valueOf(entry.score()));
            args.add(entry.member());
        }
        Long filled = redisTemplate.execute(ZSET_FILL_IF_ABSENT, List.of(key), args.toArray());
        return filled != null && filled == 1;
    }

    /** KEYS: 대상, 토큰 / ARGV: 기대 토큰, 상한, TTL(ms), score1, member1, ... 토큰이 바뀌었으면 0. */
    private static final RedisScript<Long> ZSET_FILL_IF_ABSENT_AND_UNCHANGED = RedisScript.of("""
            if (redis.call('GET', KEYS[2]) or '') ~= ARGV[1] then return 0 end
            if redis.call('EXISTS', KEYS[1]) == 1 or #ARGV < 5 then return 1 end
            for i = 4, #ARGV, 2 do
              redis.call('ZADD', KEYS[1], ARGV[i], ARGV[i + 1])
            end
            redis.call('ZREMRANGEBYRANK', KEYS[1], 0, -(tonumber(ARGV[2]) + 1))
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);

    /** 토큰이 기대값 그대로일 때만 채운다. 비교와 쓰기가 한 스크립트라 그 사이에 무효화가 끼어들 수 없다. */
    public static boolean zsetFillIfAbsentAndUnchanged(StringRedisTemplate redisTemplate, String key, String tokenKey,
                                                       String expectedToken, List<ScoredMember> entries,
                                                       int capacity, Duration ttl) {
        List<String> args = new ArrayList<>(3 + entries.size() * 2);
        args.add(expectedToken);
        args.add(String.valueOf(capacity));
        args.add(String.valueOf(ttl.toMillis()));
        for (ScoredMember entry : entries) {
            args.add(String.valueOf(entry.score()));
            args.add(entry.member());
        }
        Long result = redisTemplate.execute(ZSET_FILL_IF_ABSENT_AND_UNCHANGED, List.of(key, tokenKey), args.toArray());
        return result != null && result == 1;
    }
}

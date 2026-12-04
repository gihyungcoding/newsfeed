package com.newsfeed.common.cache;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 컬렉션형 캐시(Sorted Set)의 완전성 규칙을 원자적으로 지키는 Lua 스크립트 모음.
 *
 * <p>규칙: <b>추가는 키가 있을 때만, 채우기는 키가 없을 때만.</b>
 * 컬렉션 캐시는 "있으면 완전한 목록"이어야 읽는 쪽이 믿을 수 있다. 만료된 뒤의 쓰기가 키를
 * 새로 만들면 원소 1개짜리 목록이 생기고, 읽는 쪽은 그것을 완전한 목록으로 믿어 나머지를 잃는다.
 * 카운터 캐시가 "키가 있을 때만 증분"하는 것과 같은 원칙을 컬렉션에 적용한 것이다.
 *
 * <p><b>재구성 중에 건너뛴 추가는 토큰으로 알린다.</b> "키가 없으면 다음 재구성이 채운다"는 재구성이 그 항목의
 * 커밋 뒤에 DB를 읽을 때만 맞다. DB를 읽은 뒤 채우기 전에 추가가 지나가면 항목이 어디에도 들어가지 않는다.
 * 그래서 재구성은 DB를 읽기 전에 {@link #beginFill 토큰을 만들어 두고}, 추가는 키가 없지만 토큰이 있으면 토큰을
 * 바꾸며, 채우기는 토큰이 그대로일 때만 한다 (docs/case-studies/11, 12). 토큰이 없는(재구성 중이 아닌) 키에는
 * 아무것도 만들지 않는다.
 *
 * <p>존재 확인과 쓰기 사이에 만료가 끼어들 수 있으므로 둘을 스크립트 하나로 원자화한다.
 * 여러 키를 받는 스크립트는 Redis Cluster로 전환하면 키들이 같은 슬롯에 있어야 하므로,
 * 그때는 슬롯별로 묶어 호출해야 한다.
 */
public final class CollectionCacheScripts {

    private CollectionCacheScripts() {
    }

    /**
     * 토큰은 진행 중인 재구성(수 ms~수 초)보다 오래 살기만 하면 된다. 재구성 도중에 만료되면 채우기가 실패할 뿐이다.
     * 재구성한(또는 무효화한) 키마다 이 시간 동안 작은 키 하나가 남는다.
     */
    public static final Duration FILL_TOKEN_TTL = Duration.ofHours(1);

    /** 시간순 인덱스 키와 그 재구성 토큰 키. Redis Cluster에서는 둘이 같은 슬롯이어야 한다(hash tag 필요). */
    public record Target(String key, String tokenKey) {
    }

    public record ScoredMember(String member, long score) {
    }

    /** KEYS: 토큰 / ARGV: 새 토큰, TTL(ms). 있으면 그대로, 없으면 만들어서 돌려준다. */
    private static final RedisScript<String> BEGIN_FILL = RedisScript.of("""
            local token = redis.call('GET', KEYS[1])
            if token then return token end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
            return ARGV[1]
            """, String.class);

    /**
     * KEYS: 키1, 토큰1, 키2, 토큰2, ... / ARGV: score, member, 상한, TTL(ms), 새 토큰.
     * 키가 있으면 추가, 키가 없고 토큰이 있으면 토큰만 바꾼다(TTL 유지), 둘 다 없으면 아무것도 하지 않는다.
     */
    private static final RedisScript<Long> ZSET_ADD_IF_PRESENT_OR_SIGNAL = RedisScript.of("""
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

    /** 재구성을 시작한다 — DB를 읽기 <b>전에</b> 부른다. 돌려받은 토큰을 채울 때 넘긴다. */
    public static String beginFill(StringRedisTemplate redisTemplate, String tokenKey) {
        return redisTemplate.execute(BEGIN_FILL, List.of(tokenKey),
                UUID.randomUUID().toString(), String.valueOf(FILL_TOKEN_TTL.toMillis()));
    }

    /**
     * 키가 있는 대상에는 member를 추가하고, 키가 없지만 재구성 중인 대상에는 건너뛰었다는 사실을 토큰으로 알린다.
     * 반환값은 실제로 추가된 키 수.
     */
    public static long zsetAddIfPresentOrSignal(StringRedisTemplate redisTemplate, List<Target> targets,
                                                String member, long score, int capacity, Duration ttl) {
        if (targets.isEmpty()) {
            return 0;
        }
        List<String> keys = new ArrayList<>(targets.size() * 2);
        for (Target target : targets) {
            keys.add(target.key());
            keys.add(target.tokenKey());
        }
        Long added = redisTemplate.execute(ZSET_ADD_IF_PRESENT_OR_SIGNAL, keys,
                String.valueOf(score), member, String.valueOf(capacity), String.valueOf(ttl.toMillis()),
                UUID.randomUUID().toString());
        return added == null ? 0 : added;
    }

    /**
     * 키가 없고 토큰이 기대값 그대로일 때만 채운다. 비교와 쓰기가 한 스크립트라 그 사이에 토큰이 바뀔 수 없다.
     *
     * @return 토큰이 바뀌어 버렸으면 false. 이미 다른 요청이 채웠거나 채울 것이 없으면 true
     */
    public static boolean zsetFillIfAbsentAndUnchanged(StringRedisTemplate redisTemplate, Target target,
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
        Long result = redisTemplate.execute(ZSET_FILL_IF_ABSENT_AND_UNCHANGED,
                List.of(target.key(), target.tokenKey()), args.toArray());
        return result != null && result == 1;
    }
}

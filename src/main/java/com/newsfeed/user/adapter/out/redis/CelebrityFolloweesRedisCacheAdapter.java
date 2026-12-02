package com.newsfeed.user.adapter.out.redis;

import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.user.application.port.out.CelebrityFolloweesCachePort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 값 포맷: "{threshold}:{id},{id},..." — celebrity가 없으면 "{threshold}:".
 *
 * <p>threshold를 값에 함께 담아, 설정값이 바뀌면 이전 기준으로 계산된 결과를 miss로 취급한다.
 *
 * <p>TTL이 짧은(1분) 이유: 다른 사람의 팔로워 수가 임계값을 넘나드는 변화는 이 키를 무효화하지
 * 않는다(그 사람의 팔로워 전원의 키를 찾아 지울 수 없다). 그래서 이 결과는 최대 TTL만큼 늦을 수
 * 있고, 그 지연이 피드에 미치는 영향은 "새 celebrity의 글이 최대 1분 늦게 보임"으로 한정된다
 * (docs/case-studies/04).
 */
@Component
class CelebrityFolloweesRedisCacheAdapter implements CelebrityFolloweesCachePort {

    private static final Duration BASE_TTL = Duration.ofMinutes(1);

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;

    CelebrityFolloweesRedisCacheAdapter(StringRedisTemplate redisTemplate, RedisGuard guard) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
    }

    @Override
    public Optional<List<Long>> find(long userId, int celebrityThreshold) {
        return guard.read(() -> findDirect(userId, celebrityThreshold), Optional.empty());
    }

    private Optional<List<Long>> findDirect(long userId, int celebrityThreshold) {
        String value = redisTemplate.opsForValue().get(RedisKeys.celebrityFollowees(userId));
        if (value == null) {
            return Optional.empty();
        }
        int separator = value.indexOf(':');
        if (separator < 0 || !value.substring(0, separator).equals(String.valueOf(celebrityThreshold))) {
            return Optional.empty();
        }
        String ids = value.substring(separator + 1);
        if (ids.isEmpty()) {
            return Optional.of(List.of());
        }
        return Optional.of(Arrays.stream(ids.split(",")).map(Long::valueOf).toList());
    }

    @Override
    public void save(long userId, int celebrityThreshold, List<Long> celebrityIds) {
        guard.fill(() -> saveDirect(userId, celebrityThreshold, celebrityIds));
    }

    private void saveDirect(long userId, int celebrityThreshold, List<Long> celebrityIds) {
        String value = celebrityThreshold + ":" + celebrityIds.stream().map(String::valueOf).collect(Collectors.joining(","));
        redisTemplate.opsForValue().set(RedisKeys.celebrityFollowees(userId), value, JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public void evict(long userId) {
        guard.update(() -> evictDirect(userId), List.of(RedisKeys.celebrityFollowees(userId)));
    }

    private void evictDirect(long userId) {
        redisTemplate.delete(RedisKeys.celebrityFollowees(userId));
    }
}

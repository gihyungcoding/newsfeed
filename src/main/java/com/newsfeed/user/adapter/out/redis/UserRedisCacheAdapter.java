package com.newsfeed.user.adapter.out.redis;

import com.newsfeed.common.cache.HashBatch;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.user.application.port.out.UserCachePort;
import com.newsfeed.user.domain.User;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 사용자 식별 정보 캐시 (user:{id}). JSON 직렬화 대신 Redis Hash를 사용한다
 * — 필드가 단순 문자열 몇 개라 직렬화 라이브러리 의존 없이 다룰 수 있다.
 */
@Component
class UserRedisCacheAdapter implements UserCachePort {

    private static final Duration BASE_TTL = Duration.ofHours(1);

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;

    UserRedisCacheAdapter(StringRedisTemplate redisTemplate, RedisGuard guard) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
    }

    @Override
    public Optional<User> find(long userId) {
        return Optional.ofNullable(findAll(List.of(userId)).get(userId));
    }

    @Override
    public Map<Long, User> findAll(Collection<Long> userIds) {
        return guard.read(() -> findAllDirect(userIds), Map.of());
    }

    private Map<Long, User> findAllDirect(Collection<Long> userIds) {
        List<Long> ids = List.copyOf(userIds);
        List<Map<Object, Object>> hashes = HashBatch.getAll(redisTemplate, ids.stream().map(RedisKeys::userProfile).toList());
        Map<Long, User> found = new HashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            Map<Object, Object> fields = hashes.get(i);
            if (!fields.isEmpty()) {
                found.put(ids.get(i), new User(
                        ids.get(i),
                        (String) fields.get("username"),
                        (String) fields.get("displayName"),
                        Instant.ofEpochMilli(Long.parseLong((String) fields.get("createdAt")))));
            }
        }
        return found;
    }

    @Override
    public void save(User user) {
        saveAll(List.of(user));
    }

    @Override
    public void saveAll(List<User> users) {
        guard.fill(() -> saveAllDirect(users));
    }

    private void saveAllDirect(List<User> users) {
        Map<String, Map<String, String>> entries = new LinkedHashMap<>();
        for (User user : users) {
            entries.put(RedisKeys.userProfile(user.id()), Map.of(
                    "username", user.username(),
                    "displayName", user.displayName(),
                    "createdAt", String.valueOf(user.createdAt().toEpochMilli())));
        }
        // 지터를 둬서 동시에 적재된 프로필들이 한꺼번에 만료되지 않게 한다 (캐시 눈사태 예방)
        HashBatch.putAll(redisTemplate, entries, () -> JitteredTtl.of(BASE_TTL, 0.1));
    }
}

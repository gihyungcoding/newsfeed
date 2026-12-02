package com.newsfeed.post.adapter.out.redis;

import com.newsfeed.common.cache.HashBatch;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.post.application.port.out.PostCountCachePort;
import com.newsfeed.post.domain.PostCounts;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 횟수 캐시 (cnt:post:{id}, Hash {likes, replies}). user 컨텍스트의 UserCountRedisCacheAdapter와 같은 패턴. */
@Component
class PostCountRedisCacheAdapter implements PostCountCachePort {

    private static final Duration BASE_TTL = Duration.ofHours(1);

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;

    PostCountRedisCacheAdapter(StringRedisTemplate redisTemplate, RedisGuard guard) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
    }

    @Override
    public Map<Long, PostCounts> findAll(Collection<Long> postIds) {
        return guard.read(() -> findAllDirect(postIds), Map.of());
    }

    private Map<Long, PostCounts> findAllDirect(Collection<Long> postIds) {
        List<Long> ids = List.copyOf(postIds);
        List<Map<Object, Object>> hashes = HashBatch.getAll(redisTemplate, ids.stream().map(RedisKeys::postCounts).toList());
        Map<Long, PostCounts> found = new HashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            Map<Object, Object> fields = hashes.get(i);
            if (!fields.isEmpty()) {
                found.put(ids.get(i), new PostCounts(
                        Integer.parseInt((String) fields.get("likes")),
                        Integer.parseInt((String) fields.get("replies"))));
            }
        }
        return found;
    }

    @Override
    public void saveAll(Map<Long, PostCounts> counts) {
        guard.fill(() -> saveAllDirect(counts));
    }

    private void saveAllDirect(Map<Long, PostCounts> counts) {
        Map<String, Map<String, String>> entries = new LinkedHashMap<>();
        counts.forEach((postId, c) -> entries.put(RedisKeys.postCounts(postId), Map.of(
                "likes", String.valueOf(c.likeCount()),
                "replies", String.valueOf(c.replyCount()))));
        HashBatch.putAll(redisTemplate, entries, () -> JitteredTtl.of(BASE_TTL, 0.1));
    }

    @Override
    public void incrementIfPresent(long postId, int likeDelta, int replyDelta) {
        guard.update(() -> incrementIfPresentDirect(postId, likeDelta, replyDelta), List.of(RedisKeys.postCounts(postId)));
    }

    private void incrementIfPresentDirect(long postId, int likeDelta, int replyDelta) {
        String key = RedisKeys.postCounts(postId);
        if (!Boolean.TRUE.equals(redisTemplate.hasKey(key))) {
            return;
        }
        if (likeDelta != 0) {
            redisTemplate.opsForHash().increment(key, "likes", likeDelta);
        }
        if (replyDelta != 0) {
            redisTemplate.opsForHash().increment(key, "replies", replyDelta);
        }
    }
}

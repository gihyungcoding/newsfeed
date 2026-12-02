package com.newsfeed.post.adapter.out.redis;

import com.newsfeed.common.cache.HashBatch;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.post.application.port.out.PostCachePort;
import com.newsfeed.post.domain.Post;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 포스트 콘텐츠 캐시 (post:{id}, Hash). content/authorId/createdAt처럼 발행 후 바뀌지 않는
 * 필드만 담는다 — 좋아요/답글 횟수처럼 자주 바뀌는 값은 별도 캐시(cnt:post:{id})가 맡는다.
 */
@Component
class PostRedisCacheAdapter implements PostCachePort {

    private static final Duration BASE_TTL = Duration.ofHours(1);
    private static final String DELETED = "deleted";

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;

    PostRedisCacheAdapter(StringRedisTemplate redisTemplate, RedisGuard guard) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
    }

    @Override
    public Lookup findAll(Collection<Long> postIds) {
        return guard.read(() -> findAllDirect(postIds), Lookup.empty());
    }

    private Lookup findAllDirect(Collection<Long> postIds) {
        List<Long> ids = List.copyOf(postIds);
        List<Map<Object, Object>> hashes = HashBatch.getAll(redisTemplate, ids.stream().map(RedisKeys::post).toList());
        Map<Long, Post> found = new HashMap<>();
        Set<Long> deleted = new HashSet<>();
        for (int i = 0; i < ids.size(); i++) {
            Map<Object, Object> fields = hashes.get(i);
            if (fields.containsKey(DELETED)) {
                deleted.add(ids.get(i)); // 삭제 직후 경쟁하던 채우기가 본문 필드를 더했어도 삭제가 우선
            } else if (!fields.isEmpty()) {
                found.put(ids.get(i), toPost(ids.get(i), fields));
            }
        }
        return new Lookup(found, deleted);
    }

    @Override
    public void markDeleted(long postId) {
        String key = RedisKeys.post(postId);
        guard.update(() -> {
            redisTemplate.opsForHash().put(key, DELETED, "1");
            redisTemplate.expire(key, JitteredTtl.of(BASE_TTL, 0.1));
        }, List.of(key));
    }

    @Override
    public void save(Post post) {
        saveAll(List.of(post));
    }

    @Override
    public void saveAll(List<Post> posts) {
        guard.fill(() -> saveAllDirect(posts));
    }

    private void saveAllDirect(List<Post> posts) {
        Map<String, Map<String, String>> entries = new LinkedHashMap<>();
        for (Post post : posts) {
            entries.put(RedisKeys.post(post.id()), Map.of(
                    "authorId", String.valueOf(post.authorId()),
                    "content", post.content(),
                    "createdAt", String.valueOf(post.createdAt().toEpochMilli())));
        }
        HashBatch.putAll(redisTemplate, entries, () -> JitteredTtl.of(BASE_TTL, 0.1));
    }

    private Post toPost(long postId, Map<Object, Object> fields) {
        return new Post(
                postId,
                Long.parseLong((String) fields.get("authorId")),
                (String) fields.get("content"),
                Instant.ofEpochMilli(Long.parseLong((String) fields.get("createdAt"))));
    }
}

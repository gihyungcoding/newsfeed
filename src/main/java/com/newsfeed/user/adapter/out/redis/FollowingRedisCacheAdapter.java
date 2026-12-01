package com.newsfeed.user.adapter.out.redis;

import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.user.application.port.out.FollowingCachePort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 팔로잉 목록 캐시 (following:{userId}, Set). 현재는 무효화만 구현되어 있다. */
@Component
class FollowingRedisCacheAdapter implements FollowingCachePort {

    private final StringRedisTemplate redisTemplate;

    FollowingRedisCacheAdapter(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public void evict(long userId) {
        redisTemplate.delete(RedisKeys.following(userId));
    }
}

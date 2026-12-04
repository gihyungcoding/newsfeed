package com.newsfeed.fanout.adapter.out.redis;

import com.newsfeed.common.cache.CollectionCacheScripts;
import com.newsfeed.common.cache.CollectionCacheScripts.Target;
import com.newsfeed.common.cache.JitteredTtl;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.fanout.application.port.out.FeedCacheWritePort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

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
        Duration ttl = JitteredTtl.of(Duration.ofDays(feedCacheProperties.cacheTtlDays()), 0.1);
        CollectionCacheScripts.zsetAddIfPresentOrSignal(redisTemplate,
                followerIds.stream().map(id -> new Target(RedisKeys.feed(id), RedisKeys.feedToken(id))).toList(),
                SortableMember.encode(postId), createdAtEpochMillis, feedCacheProperties.maxSize(), ttl);
    }
}

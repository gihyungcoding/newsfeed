package com.newsfeed.feed;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.fanout.application.port.out.FeedCacheWritePort;
import com.newsfeed.feed.application.port.out.FeedCachePort;
import com.newsfeed.feed.domain.PushedPost;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 피드 재구성(DB 읽기 → 캐시 채우기) 사이에 새 글의 팬아웃이 지나가는 경우.
 *
 * <p>팬아웃은 피드 캐시가 있는 팔로워에게만 push한다. 재구성 중에는 아직 캐시가 없으므로 그 글은 push되지
 * 않고, 재구성이 읽은 DB 결과에도 없다. 이 순서를 어댑터 호출로 그대로 재현한다.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FeedRebuildRaceIntegrationTest {

    @Autowired
    FeedCachePort feedCachePort;
    @Autowired
    FeedCacheWritePort feedCacheWritePort;
    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void 재구성_중에_지나간_새_글의_팬아웃은_재구성을_다시_하게_만든다() {
        long reader = 888_889_001L;
        String token = feedCachePort.beginRebuild(reader);                 // 재구성 시작
        List<PushedPost> fromDb = List.of(new PushedPost(1L, 1_000L)); // DB를 읽음 — 아직 글 2가 없다
        feedCacheWritePort.pushToFeeds(List.of(reader), 2L, 2_000L);    // 글 2 커밋 후 팬아웃: 캐시가 없어 건너뜀

        boolean filled = feedCachePort.fillIfAbsent(reader, token, fromDb);

        assertThat(filled).as("글 2가 빠진 결과로 피드를 채우면 안 된다").isFalse();
        assertThat(redisTemplate.hasKey(RedisKeys.feed(reader))).isFalse();
        // 다시 시도한 재구성은 글 2까지 읽어서 채운다
        assertThat(feedCachePort.fillIfAbsent(reader, feedCachePort.beginRebuild(reader),
                List.of(new PushedPost(1L, 1_000L), new PushedPost(2L, 2_000L)))).isTrue();
        assertThat(redisTemplate.opsForZSet().score(RedisKeys.feed(reader), SortableMember.encode(2L))).isNotNull();
    }

    @Test
    void 재구성_중이_아닌_사용자에게는_팬아웃이_아무_키도_만들지_않는다() {
        long inactive = 888_889_002L; // 피드를 오래 보지 않은 팔로워 — 팔로워 대부분이 이렇다

        feedCacheWritePort.pushToFeeds(List.of(inactive), 3L, 3_000L);

        assertThat(redisTemplate.hasKey(RedisKeys.feed(inactive))).isFalse();
        assertThat(redisTemplate.hasKey(RedisKeys.feedToken(inactive))).isFalse();
    }
}

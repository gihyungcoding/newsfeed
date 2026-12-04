package com.newsfeed.feed;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.feed.application.port.out.FeedCachePort;
import com.newsfeed.feed.domain.PushedPost;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static com.newsfeed.support.ApiFixtures.followAndSettle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 피드 캐시가 이미 있는 사용자의 팔로우 변경이 기존 피드에 반영되는지 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class FollowFeedSyncIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    FeedCachePort feedCachePort;
    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void 새로_팔로우하면_그_사람의_지난_글이_기존_피드에_들어온다() throws Exception {
        long oldAuthor = createUser(mockMvc, "ffs-a1", "A");
        long newAuthor = createUser(mockMvc, "ffs-a2", "B");
        long reader = createUser(mockMvc, "ffs-r1", "R");
        // 지난 글의 팬아웃이 끝난 것을 목격자의 피드 캐시로 확인한다. 팬아웃이 팔로우 뒤에 처리되면
        // 일반 push로 들어와서 backfill이 없어도 통과한다
        long witness = createUser(mockMvc, "ffs-w1", "W");
        follow(witness, newAuthor);
        redisTemplate.opsForZSet().add(RedisKeys.feed(witness), SortableMember.encode(999_999_999L), 0);
        long past = createPost(mockMvc, newAuthor, "팔로우 전에 쓴 글");
        awaitFannedOut(witness, past);
        follow(reader, oldAuthor);
        long kept = createPost(mockMvc, oldAuthor, "원래 보이던 글");
        awaitFeed(reader, body -> contains(body, kept));
        assertThat(redisTemplate.hasKey(RedisKeys.feed(reader))).isTrue(); // 캐시가 없으면 재구성이 결과를 가린다

        follow(reader, newAuthor);

        awaitFeed(reader, body -> contains(body, past) && contains(body, kept));
    }

    @Test
    void 언팔로우하면_그_사람의_글이_기존_피드에서_사라지고_나머지는_남는다() throws Exception {
        long staying = createUser(mockMvc, "ffs-b1", "A");
        long leaving = createUser(mockMvc, "ffs-b2", "B");
        long reader = createUser(mockMvc, "ffs-r2", "R");
        follow(reader, staying);
        follow(reader, leaving);
        long kept = createPost(mockMvc, staying, "남을 글");
        long gone = createPost(mockMvc, leaving, "사라질 글");
        awaitFeed(reader, body -> contains(body, kept) && contains(body, gone));
        assertThat(redisTemplate.hasKey(RedisKeys.feed(reader))).isTrue();

        mockMvc.perform(delete("/api/users/{id}/follow", leaving).header("X-USER-ID", reader))
                .andExpect(status().isNoContent());

        awaitFeed(reader, body -> contains(body, kept) && !contains(body, gone));
    }

    @Test
    void 무효화_전에_시작한_재구성은_낡은_결과를_채우지_못한다() {
        long reader = 888_888_001L;
        String token = feedCachePort.beginRebuild(reader); // 요청 A: 재구성 시작, 옛 팔로잉을 읽음
        feedCachePort.invalidate(reader);           // 팔로우 변경

        boolean filled = feedCachePort.fillIfAbsent(reader, token, List.of(new PushedPost(1L, 1_000L)));

        assertThat(filled).isFalse();
        assertThat(redisTemplate.hasKey(RedisKeys.feed(reader))).isFalse();
        assertThat(feedCachePort.fillIfAbsent(reader, feedCachePort.beginRebuild(reader), List.of(new PushedPost(2L, 2_000L)))).isTrue();
        assertThat(redisTemplate.hasKey(RedisKeys.feed(reader))).isTrue();
    }

    private void follow(long follower, long target) throws Exception {
        followAndSettle(mockMvc, redisTemplate, follower, target);
    }

    private void awaitFannedOut(long userId, long postId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (redisTemplate.opsForZSet().score(RedisKeys.feed(userId), SortableMember.encode(postId)) == null) {
            assertThat(Instant.now()).isBefore(deadline);
            Thread.sleep(100);
        }
    }

    private boolean contains(String body, long postId) {
        return body.contains("\"postId\":" + postId + ",");
    }

    private void awaitFeed(long userId, Predicate<String> condition) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        String body = "";
        while (Instant.now().isBefore(deadline)) {
            body = mockMvc.perform(get("/api/feed").header("X-USER-ID", userId))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            if (condition.test(body)) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("피드가 기대 상태가 되지 않았습니다: " + body);
    }
}

package com.newsfeed.fanout;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Set;

import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * post-created는 at-least-once로 전달된다(outbox 릴레이 재전송, 컨슈머 리밸런스). 이벤트 ID로 걸러내는
 * 대신 팬아웃 자체를 멱등하게 만들었으므로, 같은 이벤트를 다시 처리해도 피드가 바뀌지 않음을 고정한다.
 * 피드 상한을 3으로 줄여 "이미 상한에 밀려난 오래된 글이 다시 오는" 경우까지 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = "newsfeed.feed.max-size=3")
class FanoutIdempotencyIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    ProcessPostCreatedUseCase processPostCreatedUseCase;

    @Test
    void 같은_이벤트를_다시_처리해도_피드가_바뀌지_않는다() throws Exception {
        long author = createUser(mockMvc, "idem-author", "Author");
        long follower = followerWithFeed(author, "idem-follower");

        processPostCreatedUseCase.handle(900_001L, author, Instant.ofEpochMilli(5_000));
        Set<TypedTuple<String>> once = feed(follower);

        processPostCreatedUseCase.handle(900_001L, author, Instant.ofEpochMilli(5_000));

        assertThat(feed(follower)).isEqualTo(once);
        assertThat(once).extracting(TypedTuple::getValue).containsOnlyOnce(SortableMember.encode(900_001L));
    }

    @Test
    void 상한에_밀려난_오래된_글이_다시_와도_최신_글을_밀어내지_않는다() throws Exception {
        long author = createUser(mockMvc, "idem-trim-author", "Author");
        long follower = followerWithFeed(author, "idem-trim-follower");
        for (long i = 1; i <= 4; i++) { // 상한 3 — 첫 글(1000ms)은 밀려난다
            processPostCreatedUseCase.handle(910_000L + i, author, Instant.ofEpochMilli(1_000 * i));
        }
        Set<TypedTuple<String>> trimmed = feed(follower);
        assertThat(trimmed).extracting(TypedTuple::getValue).doesNotContain(SortableMember.encode(910_001L));

        processPostCreatedUseCase.handle(910_001L, author, Instant.ofEpochMilli(1_000)); // 늦게 온 중복

        assertThat(feed(follower)).isEqualTo(trimmed);
    }

    /** 팬아웃은 피드 키가 있는 팔로워에게만 쓰므로, 키를 먼저 만들어 둔다. */
    private long followerWithFeed(long author, String username) throws Exception {
        long follower = createUser(mockMvc, username, "Follower");
        mockMvc.perform(post("/api/users/{id}/follow", author).header("X-USER-ID", follower))
                .andExpect(status().isNoContent());
        redisTemplate.opsForZSet().add(RedisKeys.feed(follower), SortableMember.encode(1L), 0);
        return follower;
    }

    private Set<TypedTuple<String>> feed(long userId) {
        return redisTemplate.opsForZSet().rangeWithScores(RedisKeys.feed(userId), 0, -1);
    }
}

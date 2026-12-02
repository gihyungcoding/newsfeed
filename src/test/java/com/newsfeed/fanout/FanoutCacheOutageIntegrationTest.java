package com.newsfeed.fanout;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.CacheUnavailableException;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.fanout.application.port.out.FeedCacheWritePort;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 피드 캐시 장애는 메시지의 문제가 아니므로, 메시지 결함용 정책(재시도 5회 후 DLT)으로 버리면 안 된다.
 * 그 정책의 재시도 예산(약 12.5초)보다 길게 실패를 주입하고, 복구 후 결국 팔로워 피드 캐시에 들어가는지 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "newsfeed.fanout.infra-retry.initial-interval=50ms",
        "newsfeed.fanout.infra-retry.max-interval=200ms"
})
class FanoutCacheOutageIntegrationTest {

    private static final long PLACEHOLDER_POST_ID = 999_999_999L;
    private static final int FAILURES = 10; // 메시지 결함 정책이면 5번째 재시도 뒤 DLT로 간다

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;

    @MockitoSpyBean
    FeedCacheWritePort feedCacheWritePort;

    @Test
    void 피드_캐시_장애가_길어져도_팬아웃은_DLT로_버려지지_않고_복구_후_처리된다() throws Exception {
        long author = createUser(mockMvc, "cache-outage-author", "Author");
        long follower = createUser(mockMvc, "cache-outage-follower", "Follower");
        mockMvc.perform(post("/api/users/{id}/follow", author).header("X-USER-ID", follower))
                .andExpect(status().isNoContent());
        // 피드 키가 있는 팔로워. 자리표시 멤버는 실제 postId와 겹치지 않는 값으로 둔다(새 컨텍스트의 첫 글 id는 1이다)
        redisTemplate.opsForZSet().add(RedisKeys.feed(follower), SortableMember.encode(PLACEHOLDER_POST_ID), 0);

        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (attempts.incrementAndGet() <= FAILURES) {
                throw new CacheUnavailableException("feed cache down (fault injection)", null);
            }
            return invocation.callRealMethod();
        }).when(feedCacheWritePort).pushToFeeds(anyList(), anyLong(), anyLong());

        long postId = createPost(mockMvc, author, "장애 중 글");

        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (Instant.now().isBefore(deadline)) {
            if (redisTemplate.opsForZSet().score(RedisKeys.feed(follower), SortableMember.encode(postId)) != null) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("팬아웃이 " + attempts.get() + "번 시도 후에도 피드 캐시에 반영되지 않았습니다");
    }
}

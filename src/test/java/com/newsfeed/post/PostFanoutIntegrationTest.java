package com.newsfeed.post;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 발행 파이프라인의 end-to-end 검증: 포스트 발행 → post-created Kafka 이벤트 →
 * 팬아웃 워커 소비 → 팔로워의 feed:{followerId} Redis 캐시에 postId가 나타나는지 확인한다.
 *
 * <p>Kafka 소비는 별도 스레드에서 비동기로 일어나므로, 응답이 200이어도 팬아웃이 아직
 * 끝나지 않았을 수 있다 — 그래서 결과를 즉시 단언하지 않고 폴링한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PostFanoutIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void 포스트_발행이_피드가_있는_팔로워에게만_팬아웃된다() throws Exception {
        long alice = createUser(mockMvc, "alice-fanout", "Alice");
        long bob = createUser(mockMvc, "bob-fanout", "Bob");
        long carol = createUser(mockMvc, "carol-fanout", "Carol");
        follow(bob, alice);
        follow(carol, alice);

        // bob만 피드를 한 번 조회해 피드 캐시를 만든다 (조회 시 DB에서 재구성됨). carol은 조회하지 않는다.
        createPost(mockMvc, alice, "재구성용 첫 포스트");
        mockMvc.perform(get("/api/feed").header("X-USER-ID", bob)).andExpect(status().isOk());

        long postId = createPost(mockMvc, alice, "팬아웃 대상 포스트");

        Set<String> feedMembers = awaitFeedContains(bob, postId);
        assertThat(feedMembers).contains(SortableMember.encode(postId));
        // 같은 배치로 처리된 carol은 피드 캐시가 없으므로 팬아웃이 키를 새로 만들지 않는다
        // (만들면 원소 1개짜리 "불완전한 피드"가 된다 — carol의 다음 조회가 DB에서 재구성한다)
        assertThat(redisTemplate.hasKey(RedisKeys.feed(carol))).isFalse();
    }

    private void follow(long follower, long target) throws Exception {
        mockMvc.perform(post("/api/users/{id}/follow", target).header("X-USER-ID", follower))
                .andExpect(status().isNoContent());
    }

    private Set<String> awaitFeedContains(long followerId, long postId) throws InterruptedException {
        String key = RedisKeys.feed(followerId);
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            Set<String> members = redisTemplate.opsForZSet().range(key, 0, -1);
            if (members != null && members.contains(SortableMember.encode(postId))) {
                return members;
            }
            Thread.sleep(200);
        }
        return redisTemplate.opsForZSet().range(key, 0, -1);
    }
}

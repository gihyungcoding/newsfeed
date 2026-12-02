package com.newsfeed.cache;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Predicate;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Redis 컨테이너를 실제로 멈춰(docker pause — 연결은 열려 있고 응답만 없는, 가장 나쁜 형태의 장애) 서비스가
 * 캐시 없이 계속 동작하는지, 복구 후 장애 중의 쓰기가 반영되는지 확인한다.
 *
 * <p>속성을 따로 줘서 별도 컨텍스트(= 별도 컨테이너)를 쓴다. 다른 테스트의 Redis를 멈추지 않는다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "newsfeed.redis.guard.wait-in-open-state=1s",
        "newsfeed.fanout.infra-retry.initial-interval=100ms",
        "newsfeed.fanout.infra-retry.max-interval=500ms"
})
class RedisOutageIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    GenericContainer<?> redisContainer;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    RedisGuard redisGuard;
    @Autowired
    MeterRegistry meterRegistry;

    @Test
    void Redis가_멈춰도_조회와_쓰기가_빠르게_응답하고_복구_후_장애_중의_쓰기가_반영된다() throws Exception {
        long author = createUser(mockMvc, "outage-author", "Author");
        long follower = createUser(mockMvc, "outage-follower", "Follower");
        mockMvc.perform(post("/api/users/{id}/follow", author).header("X-USER-ID", follower))
                .andExpect(status().isNoContent());
        long before = createPost(mockMvc, author, "장애 전");
        awaitFeed(follower, body -> body.contains("\"postId\":" + before + ","));
        // 횟수 캐시가 채워져 있는 상태 — 장애 중 좋아요가 이 캐시를 갱신하지 못한다
        assertThat(redisTemplate.hasKey(RedisKeys.postCounts(before))).isTrue();

        long during;
        pause();
        try {
            // 피드: 캐시 대신 DB에서 조립한다
            MvcResult feed = timed("피드 조회", () -> mockMvc.perform(get("/api/feed").header("X-USER-ID", follower))
                    .andExpect(status().isOk()).andReturn());
            assertThat(feed.getResponse().getContentAsString()).contains("\"postId\":" + before + ",");
            // 쓰기: Redis와 무관한 DB 쓰기는 그대로 성공해야 한다
            during = timed("글 작성", () -> createPost(mockMvc, author, "장애 중"));
            timed("좋아요", () -> mockMvc.perform(post("/api/posts/{id}/like", before).header("X-USER-ID", follower))
                    .andExpect(status().isNoContent()).andReturn());
            timed("프로필 조회", () -> mockMvc.perform(get("/api/users/{id}", author).header("X-USER-ID", follower))
                    .andExpect(status().isOk()).andReturn());

            // 운영자가 장애를 알아챌 수 있어야 한다 — 서킷 상태와 복구 대기 키 수가 지표로 보인다
            assertThat(circuitState("open")).isEqualTo(1.0);
            assertThat(pendingInvalidations()).isGreaterThanOrEqualTo(1.0); // 장애 중 좋아요의 횟수 캐시
        } finally {
            unpause();
        }

        // 복구 판정은 API가 아니라 Redis를 직접 본다. 서킷이 열려 있는 동안 API는 DB로 답하므로, API로 확인하면
        // 팬아웃이나 캐시 정리가 일어나지 않았어도 결과가 맞아 보인다.
        // 팬아웃: DLT로 버려지지 않고 복구를 기다렸다가 팔로워의 피드 캐시에 들어간다
        await("장애 중 글이 팔로워 피드 캐시에 들어감", () ->
                redisTemplate.opsForZSet().score(RedisKeys.feed(follower), SortableMember.encode(during)) != null);
        // 갱신을 놓친 횟수 캐시(likes=0)는 복구 후 지워진다. 그대로 두면 TTL(1시간) 동안 좋아요 0으로 보인다
        await("갱신을 놓친 횟수 캐시가 정리됨", () -> {
            Object likes = redisTemplate.opsForHash().get(RedisKeys.postCounts(before), "likes");
            return likes == null || "1".equals(likes);
        });
        assertThat(redisGuard.isOpen()).isFalse();
        await("서킷 닫힘·복구 대기 키 0", () -> circuitState("closed") == 1.0 && pendingInvalidations() == 0.0);
        // Actuator로도 같은 지표를 조회할 수 있다
        mockMvc.perform(get("/actuator/metrics/resilience4j.circuitbreaker.state").param("tag", "name:redis"))
                .andExpect(status().isOk());
    }

    private double circuitState(String state) {
        return meterRegistry.get("resilience4j.circuitbreaker.state")
                .tag("name", "redis").tag("state", state).gauge().value();
    }

    private double pendingInvalidations() {
        return meterRegistry.get("newsfeed.redis.pending.invalidations").gauge().value();
    }

    private void await(String what, java.util.function.BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (Instant.now().isBefore(deadline)) {
            try {
                if (condition.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException redisStillRecovering) {
                // 복구 직후 첫 명령이 실패할 수 있다
            }
            Thread.sleep(300);
        }
        throw new AssertionError("30초 안에 확인되지 않음: " + what);
    }

    private <T> T timed(String label, ThrowingSupplier<T> call) throws Exception {
        Instant start = Instant.now();
        T result = call.get();
        Duration took = Duration.between(start, Instant.now());
        // 수정 전에는 모든 요청이 Lettuce 기본 타임아웃(60초)을 기다린 뒤 500이었다
        assertThat(took).as(label + " 응답 시간").isLessThan(Duration.ofSeconds(5));
        return result;
    }

    private void awaitFeed(long userId, Predicate<String> condition) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        String body = "";
        while (Instant.now().isBefore(deadline)) {
            body = mockMvc.perform(get("/api/feed").header("X-USER-ID", userId))
                    .andReturn().getResponse().getContentAsString();
            if (condition.test(body)) {
                return;
            }
            Thread.sleep(300);
        }
        throw new AssertionError("30초 안에 피드가 기대 상태가 되지 않았습니다: " + body);
    }

    private void pause() {
        redisContainer.getDockerClient().pauseContainerCmd(redisContainer.getContainerId()).exec();
    }

    private void unpause() {
        redisContainer.getDockerClient().unpauseContainerCmd(redisContainer.getContainerId()).exec();
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}

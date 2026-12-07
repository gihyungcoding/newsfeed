package com.newsfeed.user;

import com.newsfeed.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 같은 두 사용자 사이의 팔로우·언팔로우가 동시에 몰려도 서버 오류 없이 끝나고, 팔로우 수가 실제 관계와 맞아야 한다.
 * 앱에서 버튼을 연타하거나, 클라이언트가 재시도하거나, 두 사람이 서로를 동시에 팔로우하는 상황이다.
 * (부하 측정 중 데드락과 낙관적 락 예외로 500이 나는 것을 발견 — docs/case-studies/15)
 */
// 사용자 두 명이 연타하는 상황이라 사용자별 요청 한도(초당 50)를 풀어, 429 없이 동시성만 본다
@SpringBootTest(properties = "newsfeed.rate-limit.requests-per-second=100000")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ConcurrentFollowIntegrationTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 30;

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void 같은_쌍의_팔로우와_언팔로우가_동시에_몰려도_서버_오류가_없고_횟수가_맞는다() throws Exception {
        long a = createUser(mockMvc, "cf-a", "A");
        long b = createUser(mockMvc, "cf-b", "B");
        Map<Integer, AtomicInteger> statuses = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            // 절반은 A→B, 절반은 B→A — 서로를 동시에 팔로우하는 경우까지 섞는다
            long follower = t % 2 == 0 ? a : b;
            long target = t % 2 == 0 ? b : a;
            futures.add(pool.submit(() -> {
                start.await();
                for (int i = 0; i < ROUNDS; i++) {
                    record(statuses, mockMvc.perform(post("/api/users/{id}/follow", target).header("X-USER-ID", follower))
                            .andReturn().getResponse().getStatus());
                    record(statuses, mockMvc.perform(delete("/api/users/{id}/follow", target).header("X-USER-ID", follower))
                            .andReturn().getResponse().getStatus());
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        // 204(처리됨)와 409(이미 팔로우 중)만 허용한다. 500은 사용자에게 "다시 시도하세요"도 못 알려 주는 실패다
        assertThat(statuses.keySet()).as("응답 코드별 횟수: " + statuses).containsAnyOf(204).doesNotContain(500);
        // 비정규화된 횟수 컬럼은 실제 follows 행 수와 같아야 한다
        for (long user : List.of(a, b)) {
            assertThat(jdbcTemplate.queryForObject("SELECT follower_count FROM users WHERE id = ?", Integer.class, user))
                    .isEqualTo(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM follows WHERE followee_id = ?", Integer.class, user));
            assertThat(jdbcTemplate.queryForObject("SELECT following_count FROM users WHERE id = ?", Integer.class, user))
                    .isEqualTo(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM follows WHERE follower_id = ?", Integer.class, user));
        }
    }

    private static void record(Map<Integer, AtomicInteger> statuses, int status) {
        statuses.computeIfAbsent(status, s -> new AtomicInteger()).incrementAndGet();
    }
}

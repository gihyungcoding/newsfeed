package com.newsfeed;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 같은 행을 가리키는 관계 쓰기(팔로우, 좋아요, 답글)가 동시에 몰려도 서버 오류 없이 끝나고,
 * 비정규화된 횟수 컬럼이 실제 행 수와 맞아야 한다.
 * 버튼 연타, 클라이언트 재시도, 맞팔로우, 인기 사용자·인기 글에 몰리는 반응이 이런 상황을 만든다.
 * (부하 측정 중 데드락과 낙관적 락 예외로 500이 나는 것을 발견 — docs/case-studies/15)
 */
// 한 사용자가 연타하는 상황도 있어 사용자별 요청 한도(초당 50)를 풀고, 429 없이 동시성만 본다
@SpringBootTest(properties = "newsfeed.rate-limit.requests-per-second=100000")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ConcurrentRelationWriteIntegrationTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 30;
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void 같은_쌍의_팔로우와_언팔로우가_동시에_몰려도_서버_오류가_없고_횟수가_맞는다() throws Exception {
        long a = user();
        long b = user();
        // 절반은 A→B, 절반은 B→A — 서로를 동시에 팔로우하는 경우까지 섞는다
        Map<Integer, AtomicInteger> statuses = runConcurrently(t -> {
            long follower = t % 2 == 0 ? a : b;
            long target = t % 2 == 0 ? b : a;
            return List.of(
                    post("/api/users/{id}/follow", target).header("X-USER-ID", follower),
                    delete("/api/users/{id}/follow", target).header("X-USER-ID", follower));
        });

        assertNoServerError(statuses);
        assertFollowCountsMatch(a, b);
    }

    @Test
    void 여러_사용자가_같은_사용자를_동시에_팔로우해도_서버_오류가_없고_횟수가_맞는다() throws Exception {
        long celebrity = user();
        List<Long> fans = users(THREADS);
        Map<Integer, AtomicInteger> statuses = runConcurrently(t -> List.of(
                post("/api/users/{id}/follow", celebrity).header("X-USER-ID", fans.get(t)),
                delete("/api/users/{id}/follow", celebrity).header("X-USER-ID", fans.get(t))));

        assertNoServerError(statuses);
        List<Long> all = new ArrayList<>(fans);
        all.add(celebrity);
        assertFollowCountsMatch(all.toArray(Long[]::new));
    }

    @Test
    void 여러_사용자가_같은_글에_동시에_좋아요를_눌러도_서버_오류가_없고_횟수가_맞는다() throws Exception {
        long postId = createPost(mockMvc, user(), "인기 글");
        // 두 스레드씩 같은 사용자 — 여러 사람의 좋아요에 한 사람의 연타가 섞인다
        List<Long> likers = users(THREADS / 2);
        Map<Integer, AtomicInteger> statuses = runConcurrently(t -> List.of(
                post("/api/posts/{id}/like", postId).header("X-USER-ID", likers.get(t / 2)),
                delete("/api/posts/{id}/like", postId).header("X-USER-ID", likers.get(t / 2))));

        assertNoServerError(statuses);
        assertThat(jdbcTemplate.queryForObject("SELECT like_count FROM posts WHERE id = ?", Integer.class, postId))
                .isEqualTo(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM post_likes WHERE post_id = ?", Integer.class, postId));
    }

    @Test
    void 여러_사용자가_같은_글에_동시에_답글을_달아도_서버_오류가_없고_횟수가_맞는다() throws Exception {
        long postId = createPost(mockMvc, user(), "인기 글");
        List<Long> repliers = users(THREADS);
        Map<Integer, AtomicInteger> statuses = runConcurrently(t -> List.of(
                post("/api/posts/{id}/replies", postId).header("X-USER-ID", repliers.get(t))
                        .contentType("application/json").content("{\"content\":\"답글\"}")));

        assertNoServerError(statuses);
        assertThat(jdbcTemplate.queryForObject("SELECT reply_count FROM posts WHERE id = ?", Integer.class, postId))
                .isEqualTo(THREADS * ROUNDS)
                .isEqualTo(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM replies WHERE post_id = ?", Integer.class, postId));
    }

    /** 스레드마다 받은 요청 목록을 ROUNDS번 반복한다. 모든 스레드가 같은 순간에 출발한다. */
    private Map<Integer, AtomicInteger> runConcurrently(IntFunction<List<RequestBuilder>> requestsOfThread) throws Exception {
        Map<Integer, AtomicInteger> statuses = new ConcurrentHashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                List<RequestBuilder> requests = requestsOfThread.apply(t);
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < ROUNDS; i++) {
                        for (RequestBuilder request : requests) {
                            int status = mockMvc.perform(request).andReturn().getResponse().getStatus();
                            statuses.computeIfAbsent(status, s -> new AtomicInteger()).incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdown();
        }
        return statuses;
    }

    /** 2xx와 409(이미 팔로우 중)만 허용한다. 500은 사용자에게 "다시 시도하세요"도 못 알려 주는 실패다. */
    private static void assertNoServerError(Map<Integer, AtomicInteger> statuses) {
        assertThat(statuses.keySet()).as("응답 코드별 횟수: " + statuses)
                .allMatch(s -> (s >= 200 && s < 300) || s == 409);
    }

    /** 비정규화된 팔로우 수는 실제 follows 행 수와 같아야 한다. */
    private void assertFollowCountsMatch(Long... userIds) {
        for (long user : userIds) {
            assertThat(jdbcTemplate.queryForObject("SELECT follower_count FROM users WHERE id = ?", Integer.class, user))
                    .isEqualTo(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM follows WHERE followee_id = ?", Integer.class, user));
            assertThat(jdbcTemplate.queryForObject("SELECT following_count FROM users WHERE id = ?", Integer.class, user))
                    .isEqualTo(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM follows WHERE follower_id = ?", Integer.class, user));
        }
    }

    private long user() throws Exception {
        int n = SEQ.incrementAndGet();
        return createUser(mockMvc, "cc-" + n, "U" + n);
    }

    private List<Long> users(int count) throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            ids.add(user());
        }
        return ids;
    }
}

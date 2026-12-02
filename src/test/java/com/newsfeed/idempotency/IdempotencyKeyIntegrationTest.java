package com.newsfeed.idempotency;

import com.newsfeed.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 응답을 받지 못한 클라이언트는 요청이 성공했는지 알 수 없어 재시도한다(타임아웃, 더블 클릭, 모바일 망
 * 재전송). 같은 Idempotency-Key로 다시 온 요청은 새로 만들지 않고 처음 결과를 돌려줘야 한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class IdempotencyKeyIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    MeterRegistry meterRegistry;

    @Test
    void 같은_키로_글_작성을_재시도하면_처음_만든_글을_돌려주고_하나만_만든다() throws Exception {
        long author = createUser(mockMvc, "idem-key-author", "Author");
        String key = UUID.randomUUID().toString();

        MvcResult first = createPostWithKey(author, key, "한 번만 올라가야 하는 글");
        MvcResult retry = createPostWithKey(author, key, "한 번만 올라가야 하는 글");

        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        assertThat(retry.getResponse().getStatus()).isEqualTo(201);
        assertThat(id(retry)).isEqualTo(id(first));
        assertThat(postCount(author)).isEqualTo(1);
        assertThat(meterRegistry.get("newsfeed.idempotency.replayed").tag("operation", "create-post").counter().count())
                .isGreaterThanOrEqualTo(1);
    }

    @Test
    void 같은_키로_동시에_보내도_글은_하나만_만들어진다() throws Exception {
        long author = createUser(mockMvc, "idem-key-race", "Author");
        String key = UUID.randomUUID().toString();
        CountDownLatch start = new CountDownLatch(1);
        Callable<MvcResult> request = () -> {
            start.await();
            return createPostWithKey(author, key, "동시 재시도");
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<MvcResult>> results = List.of(pool.submit(request), pool.submit(request));
            start.countDown();
            MvcResult a = results.get(0).get();
            MvcResult b = results.get(1).get();

            assertThat(a.getResponse().getStatus()).isEqualTo(201);
            assertThat(b.getResponse().getStatus()).isEqualTo(201);
            assertThat(id(a)).isEqualTo(id(b));
        } finally {
            pool.shutdownNow();
        }
        assertThat(postCount(author)).isEqualTo(1);
    }

    @Test
    void 같은_키를_다른_본문에_재사용하면_거절한다() throws Exception {
        long author = createUser(mockMvc, "idem-key-reuse", "Author");
        String key = UUID.randomUUID().toString();
        createPostWithKey(author, key, "첫 번째 글");

        MvcResult reused = createPostWithKey(author, key, "전혀 다른 글");

        // 클라이언트가 키를 재사용한 버그다 — 처음 글을 돌려주면 두 번째 글이 저장된 줄 착각한다
        assertThat(reused.getResponse().getStatus()).isEqualTo(422);
        assertThat(reused.getResponse().getContentAsString()).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(postCount(author)).isEqualTo(1);
    }

    @Test
    void 같은_키로_답글_작성을_재시도해도_답글과_답글_수는_하나다() throws Exception {
        long author = createUser(mockMvc, "idem-key-reply", "Author");
        long postId = createPost(mockMvc, author, "답글 받을 글");
        String key = UUID.randomUUID().toString();

        MvcResult first = createReplyWithKey(postId, author, key, "답글");
        MvcResult retry = createReplyWithKey(postId, author, key, "답글");

        assertThat(id(retry)).isEqualTo(id(first));
        String replies = mockMvc.perform(get("/api/posts/{id}/replies", postId).header("X-USER-ID", author))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(replies.split("\"id\":", -1).length - 1).isEqualTo(1);
    }

    @Test
    void 키가_없으면_기존처럼_요청마다_새로_만든다() throws Exception {
        long author = createUser(mockMvc, "idem-key-none", "Author");

        createPost(mockMvc, author, "같은 내용");
        createPost(mockMvc, author, "같은 내용");

        // 헤더는 선택이다 — 같은 내용을 두 번 올리는 것 자체는 정상적인 사용일 수 있다
        assertThat(postCount(author)).isEqualTo(2);
    }

    @Test
    void 키가_비었거나_너무_길면_거절한다() throws Exception {
        long author = createUser(mockMvc, "idem-key-invalid", "Author");

        assertThat(createPostWithKey(author, " ", "빈 키").getResponse().getStatus()).isEqualTo(400);
        assertThat(createPostWithKey(author, "k".repeat(101), "긴 키").getResponse().getStatus()).isEqualTo(400);
        assertThat(postCount(author)).isZero();
    }

    private MvcResult createPostWithKey(long author, String key, String content) throws Exception {
        return mockMvc.perform(post("/api/posts")
                        .header("X-USER-ID", author)
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("{\"content\":\"%s\"}".formatted(content)))
                .andReturn();
    }

    private MvcResult createReplyWithKey(long postId, long author, String key, String content) throws Exception {
        return mockMvc.perform(post("/api/posts/{id}/replies", postId)
                        .header("X-USER-ID", author)
                        .header("Idempotency-Key", key)
                        .contentType("application/json")
                        .content("{\"content\":\"%s\"}".formatted(content)))
                .andReturn();
    }

    private long id(MvcResult result) throws Exception {
        return Long.parseLong(result.getResponse().getContentAsString().replaceAll(".*?\"id\":(\\d+).*", "$1"));
    }

    private int postCount(long author) throws Exception {
        String body = mockMvc.perform(get("/api/users/{id}/posts", author).header("X-USER-ID", author))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return body.split("\"id\":", -1).length - 1;
    }
}

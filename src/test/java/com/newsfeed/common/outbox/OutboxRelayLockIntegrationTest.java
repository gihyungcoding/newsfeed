package com.newsfeed.common.outbox;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.messaging.Topics;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 릴레이가 브로커 응답을 기다리는 동안에도 글 작성·팔로우는 outbox에 바로 기록돼야 한다.
 *
 * <p>outbox의 목적은 요청 스레드를 브로커 상태에서 떼어 놓는 것이다 (docs/case-studies/05). 릴레이의
 * 트랜잭션이 새 행의 INSERT를 막으면, 브로커가 느리거나 죽었을 때 쓰기 요청이 다시 브로커 대기에 묶인다.
 *
 * <p>브로커 지연은 "특정 키의 발행이 응답하지 않는다"로 주입한다. 릴레이는 그 행을 집은 채 send-timeout까지
 * 기다린다 — 장애 중의 릴레이와 같은 상태다.
 *
 * <p>속성을 덮어쓰지 않고 {@code PostCreatedDeliveryIntegrationTest}와 같은 구성으로 둔다 — 컨텍스트마다
 * 컨테이너를 새로 띄우므로, 컨텍스트를 공유해 테스트 실행의 컨테이너 수를 늘리지 않는다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OutboxRelayLockIntegrationTest {

    private static final String STALLED_KEY = "relay-lock-stalled";

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    OutboxRelay outboxRelay;
    @Autowired
    OutboxProperties outboxProperties;

    /** 자동 구성 빈의 타입이 KafkaTemplate<?, ?>라 같은 타입으로 받는다. */
    @MockitoSpyBean
    KafkaTemplate<?, ?> kafkaTemplate;

    @AfterEach
    void removeStalledRow() {
        // 릴레이가 쥔 행 잠금이 풀릴 때까지(최대 send-timeout) 기다렸다가 지운다
        jdbcTemplate.update("DELETE FROM outbox_events WHERE message_key = ?", STALLED_KEY);
    }

    @Test
    void 릴레이가_브로커_응답을_기다리는_동안에도_쓰기_요청은_막히지_않는다() throws Exception {
        long author = createUser(mockMvc, "relay-lock-author", "Author");
        long target = createUser(mockMvc, "relay-lock-target", "Target");
        createPost(mockMvc, author, "예열"); // 첫 요청의 초기화 비용을 측정에서 뺀다

        doReturn(new CompletableFuture<>()) // 끝나지 않는 발행 — 응답하지 않는 브로커
                .when(stringTemplate()).send(argThat((ProducerRecord<String, String> r) -> STALLED_KEY.equals(r.key())));
        jdbcTemplate.update("INSERT INTO outbox_events (topic, message_key, payload) VALUES (?, ?, ?)",
                Topics.POST_CREATED, STALLED_KEY, "{}");
        // 릴레이가 그 행을 집고 응답을 기다리기 시작할 때까지
        verify(stringTemplate(), timeout(5_000))
                .send(argThat((ProducerRecord<String, String> r) -> STALLED_KEY.equals(r.key())));

        long postStarted = System.nanoTime();
        createPost(mockMvc, author, "릴레이 대기 중");
        Duration postElapsed = Duration.ofNanos(System.nanoTime() - postStarted);

        long followStarted = System.nanoTime();
        mockMvc.perform(post("/api/users/{id}/follow", target).header("X-USER-ID", author))
                .andExpect(status().isNoContent());
        Duration followElapsed = Duration.ofNanos(System.nanoTime() - followStarted);

        // 수정 전에는 두 요청 모두 릴레이가 커밋할 때까지(send-timeout) 기다렸다
        assertThat(postElapsed).as("글 작성").isLessThan(outboxProperties.sendTimeout().dividedBy(4));
        assertThat(followElapsed).as("팔로우").isLessThan(outboxProperties.sendTimeout().dividedBy(4));

        // 잠금을 줄여도 다른 인스턴스의 릴레이는 집힌 행을 건너뛴다 — 같은 이벤트를 동시에 보내지 않는다
        outboxRelay.relay();
        verify(stringTemplate(), times(1))
                .send(argThat((ProducerRecord<String, String> r) -> STALLED_KEY.equals(r.key())));
    }

    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, String> stringTemplate() {
        return (KafkaTemplate<String, String>) kafkaTemplate;
    }
}

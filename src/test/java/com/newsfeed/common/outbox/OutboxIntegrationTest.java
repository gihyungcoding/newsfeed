package com.newsfeed.common.outbox;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.messaging.Topics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.IllegalTransactionStateException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class OutboxIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    OutboxAppender outboxAppender;
    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    ConsumerFactory<String, String> consumerFactory;
    @Autowired
    MeterRegistry meterRegistry;

    @Test
    void 트랜잭션_밖에서는_outbox에_기록할_수_없다() {
        // 도메인 변경과 함께 커밋되지 않는 이벤트 기록은 이 패턴의 보장을 깨므로 실수로 취급한다
        assertThatThrownBy(() -> outboxAppender.append("post-created", "1", "{}"))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void 발행된_이벤트는_outbox에서_지워진다() throws Exception {
        long author = createUser(mockMvc, "outbox-author", "Author");
        long postId = createPost(mockMvc, author, "outbox");

        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline) && pending(postId) > 0) {
            Thread.sleep(100);
        }
        assertThat(pending(postId)).isZero();

        // 지표: outbox 적체 게이지가 등록돼 있고, 팬아웃까지 걸린 시간이 기록된다
        assertThat(meterRegistry.get("newsfeed.outbox.oldest.age").gauge()).isNotNull();
        Instant until = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(until) && fanoutDelayCount() == 0) {
            Thread.sleep(100);
        }
        assertThat(fanoutDelayCount()).isPositive();
    }

    private long fanoutDelayCount() {
        Timer timer = meterRegistry.find("newsfeed.fanout.event.delay").timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    void 발행된_이벤트에는_outbox_행_id가_event_id_헤더로_실린다() throws Exception {
        long author = createUser(mockMvc, "outbox-header-author", "Author");
        long postId = createPost(mockMvc, author, "outbox header");

        try (Consumer<String, String> consumer = consumerFactory.createConsumer("outbox-header-verifier", "outbox-header")) {
            consumer.subscribe(List.of(Topics.POST_CREATED));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.value().contains("\"postId\":" + postId + ",")) {
                        Header eventId = record.headers().lastHeader(OutboxRelay.EVENT_ID_HEADER);
                        assertThat(eventId).isNotNull();
                        assertThat(new String(eventId.value(), StandardCharsets.UTF_8)).matches("\\d+");
                        return;
                    }
                }
            }
        }
        throw new AssertionError("postId=" + postId + " 이벤트를 토픽에서 찾지 못했습니다");
    }

    private int pending(long postId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE payload LIKE ?",
                Integer.class, "%\"postId\":" + postId + ",%");
    }
}

package com.newsfeed.fanout;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.cache.SortableMember;
import com.newsfeed.common.messaging.Topics;
import com.newsfeed.fanout.adapter.in.messaging.FanoutConsumerErrorConfig;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static com.newsfeed.support.ApiFixtures.followAndSettle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * DLT에 들어간 메시지를, 원인을 고친 뒤 원래 토픽으로 되돌려 처리하게 하는 운영 도구(관리 포트의
 * {@code /actuator/deadletters}). 장애는 FanoutDeadLetterIntegrationTest처럼 "특정 작성자의 팬아웃이 계속
 * 실패"로 주입해, 실제 오류 처리기를 거쳐 DLT에 쌓이게 한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.server.port=0",
                "management.prometheus.metrics.export.enabled=true", // 테스트는 기본으로 내보내기를 끈다
                "newsfeed.management.auth.monitor-password={noop}test-monitor",
                "newsfeed.management.auth.operator-password={noop}test-operator"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class DeadLetterReplayIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    KafkaTemplate<String, String> kafkaTemplate;
    @Autowired
    ConsumerFactory<String, String> consumerFactory;
    @LocalManagementPort
    int managementPort;

    @MockitoSpyBean
    ProcessPostCreatedUseCase processPostCreatedUseCase;

    @Test
    void 원인을_고친_뒤_재처리하면_DLT의_글이_팔로워_피드에_들어간다() throws Exception {
        long author = createUser(mockMvc, "replay-author", "Author");
        long follower = createUser(mockMvc, "replay-follower", "Follower");
        followAndSettle(mockMvc, redisTemplate, follower, author);
        redisTemplate.opsForZSet().add(RedisKeys.feed(follower), SortableMember.encode(999_999_999L), 0); // 피드 캐시 있음
        doThrow(new IllegalStateException("팬아웃 장애 (fault injection)"))
                .when(processPostCreatedUseCase).handle(anyLong(), eq(author), any());
        long lost = createPost(mockMvc, author, "DLT로 갈 글");
        awaitInDeadLetter(lost);
        assertThat(inFeed(follower, lost)).isFalse();
        // 재처리 전에 무엇이 왜 쌓였는지 볼 수 있다
        String pending = management().get().uri("/actuator/deadletters").retrieve().body(String.class);
        assertThat(pending).contains("\\\"postId\\\":" + lost + ",").contains("팬아웃 장애 (fault injection)");

        reset(processPostCreatedUseCase); // 원인을 고쳤다
        String result = management().post().uri("/actuator/deadletters/{topic}", Topics.POST_CREATED)
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":100}")
                .retrieve().body(String.class);

        assertThat(result).contains("\"replayed\":");
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (!inFeed(follower, lost)) {
            assertThat(Instant.now()).as("재처리한 글이 피드에 들어가지 않음").isBefore(deadline);
            Thread.sleep(200);
        }
    }

    @Test
    void 재처리_한도를_넘긴_메시지는_원래_토픽으로_보내지_않고_보류한다() throws Exception {
        ProducerRecord<String, String> poison = new ProducerRecord<>(FanoutConsumerErrorConfig.POST_CREATED_DLT, 0, "1",
                "{\"postId\":888000111,\"authorId\":1,\"createdAt\":1000}");
        poison.headers().add("dlt-replay-count", "3".getBytes(StandardCharsets.UTF_8));
        kafkaTemplate.send(poison).get();

        String result = management().post().uri("/actuator/deadletters/{topic}", Topics.POST_CREATED)
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":100}")
                .retrieve().body(String.class);

        assertThat(result).contains("\"parked\":1");
        try (Consumer<String, String> consumer = consumerFactory.createConsumer("replay-verifier", "replay-test")) {
            consumer.subscribe(List.of(Topics.POST_CREATED));
            Instant until = Instant.now().plus(Duration.ofSeconds(5));
            while (Instant.now().isBefore(until)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    assertThat(record.value()).as("보류할 메시지가 원래 토픽으로 갔다").doesNotContain("888000111");
                }
            }
        }
    }

    @Test
    void 곧바로_다시_실패하는_메시지도_한_번의_실행에서는_한_번만_보내고_횟수를_남긴다() throws Exception {
        // 역직렬화 실패는 재시도 없이 바로 DLT로 간다 — 재처리하자마자 DLT 끝에 다시 쌓인다
        drainOtherDeadLetters();
        String malformed = "not-json-" + System.nanoTime();
        kafkaTemplate.send(FanoutConsumerErrorConfig.POST_CREATED_DLT, 0, "1", malformed).get();

        String result = management().post().uri("/actuator/deadletters/{topic}", Topics.POST_CREATED)
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":100}")
                .retrieve().body(String.class);

        // 실행을 시작한 뒤 돌아온 것은 이번 실행이 다시 집지 않는다 — 집으면 한도까지 돌다가 보류된다
        assertThat(result).contains("\"replayed\":1,").contains("\"parked\":0,");
        // 다시 DLT로 돌아온 메시지에 재처리 횟수가 남는다 (오류 처리기가 원본 헤더를 옮긴다)
        try (Consumer<String, String> consumer = consumerFactory.createConsumer("replay-count-verifier", "replay-count")) {
            consumer.subscribe(List.of(FanoutConsumerErrorConfig.POST_CREATED_DLT));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    Header count = record.headers().lastHeader("dlt-replay-count");
                    if (malformed.equals(record.value()) && count != null) {
                        assertThat(new String(count.value(), StandardCharsets.UTF_8)).isEqualTo("1");
                        return;
                    }
                }
            }
        }
        throw new AssertionError("재처리한 메시지가 횟수 헤더와 함께 DLT로 돌아오지 않았습니다");
    }

    /** 앞선 테스트가 남긴 DLT 메시지를 먼저 처리해, 이 테스트의 결과 수에 섞이지 않게 한다. */
    private void drainOtherDeadLetters() {
        management().post().uri("/actuator/deadletters/{topic}", Topics.POST_CREATED)
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":1000}").retrieve().toBodilessEntity();
    }

    @Test
    void 재처리_횟수_헤더가_잘못된_메시지는_실행을_멈추지_않고_보류한다() throws Exception {
        drainOtherDeadLetters();
        for (String bad : List.of("abc", "-5")) {
            ProducerRecord<String, String> record = new ProducerRecord<>(FanoutConsumerErrorConfig.POST_CREATED_DLT, 0, "1",
                    "{\"postId\":888000222,\"authorId\":1,\"createdAt\":1000}");
            record.headers().add("dlt-replay-count", bad.getBytes(StandardCharsets.UTF_8));
            kafkaTemplate.send(record).get();
        }

        String result = management().post().uri("/actuator/deadletters/{topic}", Topics.POST_CREATED)
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":100}")
                .retrieve().body(String.class);

        assertThat(result).contains("\"replayed\":0,").contains("\"parked\":2,");
    }

    @Test
    void 재처리할_수_없는_토픽은_거부한다() {
        Integer status = management().post().uri("/actuator/deadletters/{topic}", "unknown-topic")
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":1}")
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(status).isEqualTo(400);
    }

    /** DLT 조회·재처리는 운영자 계정만 할 수 있다 (docs/case-studies/17). */
    private RestClient management() {
        return RestClient.builder().baseUrl("http://localhost:" + managementPort)
                .defaultHeaders(h -> h.setBasicAuth("operator", "test-operator")).build();
    }

    private boolean inFeed(long userId, long postId) {
        return redisTemplate.opsForZSet().score(RedisKeys.feed(userId), SortableMember.encode(postId)) != null;
    }

    private void awaitInDeadLetter(long postId) {
        try (Consumer<String, String> consumer = consumerFactory.createConsumer("dlt-wait", "dlt-wait")) {
            consumer.subscribe(List.of(FanoutConsumerErrorConfig.POST_CREATED_DLT));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(40)); // 백오프 합계 약 12.5초
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.value().contains("\"postId\":" + postId + ",")) {
                        return;
                    }
                }
            }
        }
        throw new AssertionError("postId=" + postId + " 메시지가 DLT에 도착하지 않았습니다");
    }
}

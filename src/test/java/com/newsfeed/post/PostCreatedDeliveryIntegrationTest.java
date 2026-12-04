package com.newsfeed.post;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.messaging.Topics;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static com.newsfeed.support.ApiFixtures.followAndSettle;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 포스트가 커밋됐다면, Kafka 발행이 한 번 실패해도 결국 팔로워 피드에 도착해야 한다.
 *
 * <p>브로커 장애를 "post-created 발행이 한 번 실패"로 주입한다. 팔로워의 피드 키를 먼저 만들어
 * 두는 이유: 피드 키가 없으면 다음 조회가 DB에서 피드를 재구성해, 유실된 이벤트가 우연히 가려진다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PostCreatedDeliveryIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;

    /** 자동 구성 빈의 타입이 KafkaTemplate<?, ?>라 같은 타입으로 받는다. */
    @MockitoSpyBean
    KafkaTemplate<?, ?> kafkaTemplate;

    @Test
    void 커밋된_포스트는_발행이_한_번_실패해도_팔로워_피드에_도착한다() throws Exception {
        long author = createUser(mockMvc, "delivery-author", "Author");
        long follower = createUser(mockMvc, "delivery-follower", "Follower");
        followAndSettle(mockMvc, redisTemplate, follower, author);
        long before = createPost(mockMvc, author, "장애 전");
        awaitFeedContains(follower, before); // 피드 키가 생긴다

        clearInvocations(kafkaTemplate);
        doReturn(CompletableFuture.failedFuture(new KafkaException("broker unavailable (fault injection)")))
                .doCallRealMethod()
                .when(stringTemplate()).send(argThat((ProducerRecord<String, String> r) -> Topics.POST_CREATED.equals(r.topic())));

        long during = createPost(mockMvc, author, "발행 실패 중");

        awaitFeedContains(follower, during);
        // 주입한 실패가 실제로 일어났는지(스텁이 맞물렸는지) 확인한다 — 아니면 이 테스트는 장애 없이도 통과한다
        verify(stringTemplate(), atLeast(2)).send(argThat((ProducerRecord<String, String> r) -> Topics.POST_CREATED.equals(r.topic())));
    }

    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, String> stringTemplate() {
        return (KafkaTemplate<String, String>) kafkaTemplate;
    }

    private void awaitFeedContains(long userId, long postId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Instant.now().isBefore(deadline)) {
            String body = mockMvc.perform(get("/api/feed").header("X-USER-ID", userId))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            if (body.contains("\"postId\":" + postId + ",")) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("팔로워 피드에 postId=" + postId + "가 20초 안에 나타나지 않았습니다");
    }
}

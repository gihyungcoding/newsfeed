package com.newsfeed.fanout;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.fanout.adapter.in.messaging.FanoutConsumerErrorConfig;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * 재시도로도 처리하지 못한 팬아웃 메시지는 로그만 남기고 버려지는 대신 DLT로 옮겨져야 한다.
 * 장애는 "특정 포스트의 팬아웃이 계속 실패"로 주입한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class FanoutDeadLetterIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    ConsumerFactory<String, String> consumerFactory;
    @Autowired
    MeterRegistry meterRegistry;

    @MockitoSpyBean
    ProcessPostCreatedUseCase processPostCreatedUseCase;

    @Test
    void 재시도로도_실패한_팬아웃_메시지는_DLT에_남는다() throws Exception {
        long author = createUser(mockMvc, "dlt-author", "Author");
        long poisonPostId = createPostThatFailsFanout(author);

        try (Consumer<String, String> consumer = consumerFactory.createConsumer("dlt-verifier", "dlt-test")) {
            consumer.subscribe(List.of(FanoutConsumerErrorConfig.POST_CREATED_DLT));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(40)); // 백오프 합계 약 12.5초
            while (Instant.now().isBefore(deadline)) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (record.value().contains("\"postId\":" + poisonPostId + ",")) {
                        assertThat(meterRegistry.get("newsfeed.fanout.dead.letter").counter().count()).isGreaterThanOrEqualTo(1);
                        return;
                    }
                }
            }
        }
        throw new AssertionError("postId=" + poisonPostId + " 메시지가 DLT에 도착하지 않았습니다");
    }

    private long createPostThatFailsFanout(long author) throws Exception {
        // postId는 발행 전에는 모르므로, 이 작성자의 팬아웃을 모두 실패시킨다
        doThrow(new IllegalStateException("팬아웃 저장소 장애 (fault injection)"))
                .when(processPostCreatedUseCase).handle(anyLong(), eq(author), any());
        return createPost(mockMvc, author, "팬아웃이 계속 실패하는 글");
    }
}

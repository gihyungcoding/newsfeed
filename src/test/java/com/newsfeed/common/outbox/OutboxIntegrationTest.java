package com.newsfeed.common.outbox;

import com.newsfeed.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.IllegalTransactionStateException;

import java.time.Duration;
import java.time.Instant;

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
    }

    private int pending(long postId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM outbox_events WHERE payload LIKE ?",
                Integer.class, "%\"postId\":" + postId + ",%");
    }
}

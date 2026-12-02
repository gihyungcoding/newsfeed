package com.newsfeed.common.outbox;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 발행할 이벤트를 outbox_events에 기록한다. 실제 Kafka 발행은 {@link OutboxRelay}가 한다.
 *
 * <p>{@code MANDATORY}: 반드시 호출자의 트랜잭션 안에서만 기록한다. 도메인 변경과 이벤트 기록이
 * 함께 커밋되거나 함께 롤백되는 것이 이 패턴의 전부라서, 트랜잭션 밖 호출은 실수이므로 예외로 막는다.
 */
@Component
public class OutboxAppender {

    private final JdbcTemplate jdbcTemplate;

    OutboxAppender(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(String topic, String key, String payload) {
        jdbcTemplate.update("INSERT INTO outbox_events (topic, message_key, payload) VALUES (?, ?, ?)",
                topic, key, payload);
    }
}

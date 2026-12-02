package com.newsfeed.common.idempotency;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 보관 기간이 지난 멱등키를 지운다. 한 번에 1,000건씩 끊어 지워 긴 잠금을 피한다. */
@Component
class IdempotencyKeyPurger {

    private static final int BATCH = 1_000;

    private final JdbcTemplate jdbcTemplate;
    private final IdempotencyProperties properties;

    IdempotencyKeyPurger(JdbcTemplate jdbcTemplate, IdempotencyProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${newsfeed.idempotency.purge-interval}")
    void purge() {
        int deleted;
        do {
            deleted = jdbcTemplate.update(
                    "DELETE FROM idempotency_keys WHERE created_at < NOW(3) - INTERVAL ? SECOND LIMIT " + BATCH,
                    properties.retention().toSeconds());
        } while (deleted == BATCH);
    }
}

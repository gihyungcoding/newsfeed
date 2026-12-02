-- Transactional Outbox: 도메인 변경과 같은 트랜잭션에서 이벤트를 기록하고, 릴레이가 Kafka로 발행한다.
-- 발행에 성공한 행은 지운다 — 테이블에는 "아직 발행되지 않은 이벤트"만 남으므로 PK 순서 조회로 충분하다.
CREATE TABLE outbox_events (
    id            BIGINT       NOT NULL AUTO_INCREMENT,
    topic         VARCHAR(100) NOT NULL,
    message_key   VARCHAR(100) NOT NULL,
    payload       TEXT         NOT NULL,
    created_at    TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    attempts      INT          NOT NULL DEFAULT 0,
    last_error    VARCHAR(500) NULL,
    PRIMARY KEY (id)
);

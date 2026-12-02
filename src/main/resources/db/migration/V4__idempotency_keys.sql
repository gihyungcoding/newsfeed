-- API 멱등키: 클라이언트가 같은 의도의 요청을 재시도해도 리소스를 한 번만 만든다.
-- 리소스 INSERT와 같은 트랜잭션에서 기록하므로 "키만 있고 리소스는 없는" 상태가 생기지 않는다.
CREATE TABLE idempotency_keys (
    user_id      BIGINT       NOT NULL,
    idem_key     VARCHAR(100) NOT NULL,
    operation    VARCHAR(50)  NOT NULL,
    request_hash CHAR(64)     NOT NULL,
    resource_id  BIGINT       NULL,
    created_at   TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    -- 키는 사용자별 네임스페이스다 — 다른 사용자의 키와 충돌하거나 남의 결과를 받아 가지 않는다
    PRIMARY KEY (user_id, idem_key),
    KEY idx_idempotency_keys_created (created_at)
);

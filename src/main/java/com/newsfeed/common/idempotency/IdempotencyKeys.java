package com.newsfeed.common.idempotency;

import com.newsfeed.common.error.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * 같은 멱등키로 온 요청은 리소스를 다시 만들지 않고 처음 만든 리소스를 돌려준다.
 *
 * <p>동작 순서 (모두 호출자의 트랜잭션 안):
 * <ol>
 *   <li>키를 <b>먼저</b> INSERT한다. 같은 키로 동시에 들어온 요청은 InnoDB가 PK 잠금에서 기다리게 하고,
 *       앞 요청이 커밋되면 중복 키 오류를, 롤백되면 성공을 돌려준다. 그래서 "처리 중" 상태를 따로 두지
 *       않아도 리소스는 한 번만 만들어진다.</li>
 *   <li>INSERT에 성공하면 리소스를 만들고 그 ID를 키에 기록한다. 리소스 생성이 실패하면 키 기록도 함께
 *       롤백되어, 다음 재시도가 처음부터 다시 처리된다.</li>
 *   <li>중복 키 오류면 기존 키를 <b>잠금 읽기(FOR SHARE)</b>로 다시 읽는다. REPEATABLE READ의 일반
 *       SELECT는 트랜잭션의 스냅샷을 보므로, 방금 커밋된 앞 요청의 행이 보이지 않을 수 있다.</li>
 * </ol>
 *
 * <p>{@code MANDATORY}: 키 기록과 리소스 생성이 같은 트랜잭션이어야 한다. 키를 Redis 등 다른 저장소에
 * 두면 "키만 남고 리소스는 없음" 또는 그 반대가 생긴다 (docs/case-studies/06).
 */
@Component
public class IdempotencyKeys {

    private final JdbcTemplate jdbcTemplate;
    private final MeterRegistry meterRegistry;

    IdempotencyKeys(JdbcTemplate jdbcTemplate, MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        this.meterRegistry = meterRegistry;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T execute(IdempotentRequest request, Supplier<T> create, ToLongFunction<T> idOf,
                         LongFunction<T> loadExisting) {
        try {
            jdbcTemplate.update(
                    "INSERT INTO idempotency_keys (user_id, idem_key, operation, request_hash) VALUES (?, ?, ?, ?)",
                    request.userId(), request.key(), request.operation(), request.requestHash());
        } catch (DuplicateKeyException replay) {
            long existing = existingResourceId(request);
            // 재생이 많으면 클라이언트의 재시도가 과하거나 응답이 자주 유실된다는 신호다
            meterRegistry.counter("newsfeed.idempotency.replayed", "operation", request.operation()).increment();
            return loadExisting.apply(existing);
        }
        T created = create.get();
        jdbcTemplate.update("UPDATE idempotency_keys SET resource_id = ? WHERE user_id = ? AND idem_key = ?",
                idOf.applyAsLong(created), request.userId(), request.key());
        return created;
    }

    private long existingResourceId(IdempotentRequest request) {
        Stored stored = jdbcTemplate.queryForObject(
                "SELECT operation, request_hash, resource_id FROM idempotency_keys "
                        + "WHERE user_id = ? AND idem_key = ? FOR SHARE",
                (rs, i) -> new Stored(rs.getString("operation"), rs.getString("request_hash"), rs.getLong("resource_id")),
                request.userId(), request.key());
        if (!stored.operation().equals(request.operation()) || !stored.requestHash().equals(request.requestHash())) {
            // 클라이언트가 키를 재사용한 버그다. 처음 결과를 돌려주면 새 요청이 처리된 줄 착각한다
            throw ApiException.unprocessable("IDEMPOTENCY_KEY_REUSED",
                    "같은 Idempotency-Key가 다른 요청에 이미 사용되었습니다");
        }
        return stored.resourceId();
    }

    private record Stored(String operation, String requestHash, long resourceId) {
    }
}

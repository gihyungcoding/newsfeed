package com.newsfeed.common.outbox;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * outbox_events를 주기적으로 읽어 Kafka로 발행하고, 브로커가 받았음을 확인한 행만 지운다.
 *
 * <p>전달 보장은 at-least-once다. 발행에 성공한 뒤 행을 지우기 전에 프로세스가 죽으면 다음
 * 주기에 같은 이벤트를 다시 보낸다 — 컨슈머(팬아웃)는 ZADD라 중복 수신에 멱등하다. 멱등하지 않은
 * 컨슈머를 위해 outbox 행 id를 {@value #EVENT_ID_HEADER} 헤더로 함께 보낸다.
 *
 * <p>{@code FOR UPDATE SKIP LOCKED}: 앱 인스턴스가 여러 대여도 같은 행을 동시에 집지 않는다.
 * 잠금은 배치를 보내고 응답을 기다리는 동안 유지되므로, 대기 상한(send-timeout)을 짧게 둔다.
 *
 * <p><b>READ COMMITTED.</b> 기본 격리 수준(REPEATABLE READ)에서 {@code ORDER BY id LIMIT … FOR UPDATE}는
 * 읽은 행과 함께 그 뒤의 간격(테이블 끝까지)도 잠근다. outbox의 id는 AUTO_INCREMENT라 모든 새 행이 그 간격에
 * 들어가므로, 릴레이가 브로커 응답을 기다리는 동안 글 작성·팔로우의 INSERT가 전부 멈췄다 — 브로커가 죽으면
 * send-timeout(10초)씩. READ COMMITTED는 검색에 간격 잠금을 쓰지 않아 집은 행만 잠근다. 이 트랜잭션은
 * 집은 행을 지우거나 실패를 기록할 뿐이라 반복 읽기 보장이 필요 없다. (docs/case-studies/16)
 */
@Component
public class OutboxRelay {

    /** 이벤트 식별자 헤더. 값은 outbox 행 id(UTF-8 십진 문자열)로, 재전송돼도 바뀌지 않는다. */
    public static final String EVENT_ID_HEADER = "event-id";

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final OutboxProperties properties;

    OutboxRelay(JdbcTemplate jdbcTemplate, KafkaTemplate<String, String> kafkaTemplate, OutboxProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${newsfeed.outbox.poll-interval}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void relay() {
        List<Row> rows = jdbcTemplate.query(
                "SELECT id, topic, message_key, payload FROM outbox_events ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Row(rs.getLong("id"), rs.getString("topic"), rs.getString("message_key"), rs.getString("payload")),
                properties.batchSize());
        if (rows.isEmpty()) {
            return;
        }

        // 한 건씩 응답을 기다리면 잠금 시간이 행 수에 비례한다 — 모두 보낸 뒤 한꺼번에 기다린다
        List<CompletableFuture<?>> sends = new ArrayList<>(rows.size());
        for (Row row : rows) {
            sends.add(send(row));
        }
        try {
            CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new))
                    .get(properties.sendTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            // 개별 결과는 아래에서 행마다 판정한다
        }

        List<Object[]> published = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            CompletableFuture<?> send = sends.get(i);
            if (send.isDone() && !send.isCompletedExceptionally()) {
                published.add(new Object[]{row.id()});
            } else {
                String error = send.isDone() ? send.exceptionNow().toString() : "브로커 응답 대기 시간 초과";
                jdbcTemplate.update("UPDATE outbox_events SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                        error.length() > 500 ? error.substring(0, 500) : error, row.id());
            }
        }
        if (!published.isEmpty()) {
            jdbcTemplate.batchUpdate("DELETE FROM outbox_events WHERE id = ?", published);
        }
        if (published.size() < rows.size()) {
            log.warn("outbox 발행 실패 {}건 — 다음 주기에 재시도한다", rows.size() - published.size());
        }
    }

    private CompletableFuture<?> send(Row row) {
        ProducerRecord<String, String> record = new ProducerRecord<>(row.topic(), row.key(), row.payload());
        // 재전송돼도 같은 값이다 — 중복 수신에 멱등하지 않은 컨슈머가 생기면 이 값으로 걸러낸다
        record.headers().add(EVENT_ID_HEADER, String.valueOf(row.id()).getBytes(StandardCharsets.UTF_8));
        try {
            return kafkaTemplate.send(record);
        } catch (RuntimeException e) {
            // 메타데이터 대기 초과처럼 send() 자체가 던지는 경우도 행 단위 실패로 다룬다
            return CompletableFuture.failedFuture(e);
        }
    }

    private record Row(long id, String topic, String key, String payload) {
    }
}

package com.newsfeed.common.outbox;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * outbox 적체 지표. 브로커 장애나 릴레이 정지를 알아채는 가장 직접적인 신호다.
 *
 * <ul>
 *   <li>{@code newsfeed.outbox.pending}: 아직 발행되지 않은 이벤트 수</li>
 *   <li>{@code newsfeed.outbox.oldest.age}: 가장 오래된 미발행 이벤트의 나이(초) — 정상이면 폴링 주기(0.2초) 안팎.
 *       건수보다 이 값으로 경보를 건다. 트래픽이 많을 때의 일시적 적체와 발행이 멈춘 상태를 구분할 수 있다.</li>
 * </ul>
 *
 * <p>값은 5초마다 DB에서 읽어 둔다. 지표 수집 요청마다 DB를 치지 않게 하기 위함이다.
 * 나이는 DB 시계 기준으로 계산해 앱과 DB의 시계 차이에 영향받지 않는다.
 */
@Component
class OutboxMetrics {

    private final JdbcTemplate jdbcTemplate;
    private final AtomicLong pending = new AtomicLong();
    private final AtomicLong oldestAgeMillis = new AtomicLong();

    OutboxMetrics(JdbcTemplate jdbcTemplate, MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        Gauge.builder("newsfeed.outbox.pending", pending, AtomicLong::get)
                .description("발행되지 않은 outbox 이벤트 수").register(meterRegistry);
        Gauge.builder("newsfeed.outbox.oldest.age", oldestAgeMillis, v -> v.get() / 1000.0)
                .baseUnit("seconds").description("가장 오래된 미발행 outbox 이벤트의 나이").register(meterRegistry);
    }

    @Scheduled(fixedDelay = 5_000)
    void refresh() {
        jdbcTemplate.query("SELECT COUNT(*) AS pending, "
                        + "COALESCE(TIMESTAMPDIFF(MICROSECOND, MIN(created_at), NOW(3)) DIV 1000, 0) AS oldest_ms "
                        + "FROM outbox_events",
                rs -> {
                    pending.set(rs.getLong("pending"));
                    oldestAgeMillis.set(rs.getLong("oldest_ms"));
                });
    }
}

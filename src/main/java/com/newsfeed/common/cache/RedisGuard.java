package com.newsfeed.common.cache;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 모든 Redis 접근이 거치는 관문. Redis는 캐시(보조 저장소)이므로 장애가 나도 서비스가 멈추면 안 된다.
 *
 * <p>서킷 브레이커: 실패가 쌓이면 일정 시간 Redis 호출을 아예 하지 않고 즉시 대체 경로로 간다. 없으면
 * 장애 중 모든 요청이 Redis 호출마다 타임아웃(300ms)을 기다리고, 요청당 호출이 10번이면 3초가 된다.
 *
 * <p>호출 성격별로 실패를 다르게 다룬다:
 * <ul>
 *   <li>{@link #read}: 조회 — 실패하면 캐시 miss로 보고 대체값을 돌려준다. 호출자는 DB로 간다.</li>
 *   <li>{@link #fill}: 캐시 채우기 — 실패하면 건너뛴다. 다음 조회가 다시 채운다.</li>
 *   <li>{@link #update}: 이미 있는 캐시의 갱신(증분·추가·무효화) — 실패하면 그 키를 기억했다가 복구 후
 *       지운다. 갱신을 놓친 캐시를 그대로 두면 Redis가 데이터를 들고 돌아왔을 때(재시작 후 RDB 적재,
 *       네트워크 단절 회복) 틀린 값을 TTL 동안 보여 준다.</li>
 *   <li>{@link #require}: 캐시가 원천이거나 반드시 써야 하는 곳 — {@link CacheUnavailableException}을 던진다.</li>
 * </ul>
 */
@Component
public class RedisGuard {

    private static final Logger log = LoggerFactory.getLogger(RedisGuard.class);
    private static final int DRAIN_BATCH = 1_000;

    private final StringRedisTemplate redisTemplate;
    private final CircuitBreaker breaker;
    private final int maxPendingInvalidations;
    private final Set<String> pendingInvalidations = ConcurrentHashMap.newKeySet();
    private volatile Throwable lastError;

    public RedisGuard(StringRedisTemplate redisTemplate, RedisGuardProperties properties) {
        this(redisTemplate, properties, new SimpleMeterRegistry());
    }

    @Autowired
    public RedisGuard(StringRedisTemplate redisTemplate, RedisGuardProperties properties, MeterRegistry meterRegistry) {
        this.redisTemplate = redisTemplate;
        this.maxPendingInvalidations = properties.maxPendingInvalidations();
        CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .minimumNumberOfCalls(properties.minimumCalls())
                // 시간 기준 창: "최근 N초 호출 중 절반 실패". 예전의 "최근 20건 중 절반"은 초당 수천 건을 부르는 지금
                // 몇 ms 분량이라, 0.3초 순간 정지에 진행 중이던 호출 10여 건이 함께 타임아웃나면 서킷이 5초간 열렸다
                // (docs/case-studies/14). 대가: 진짜 장애도 창 길이만큼 늦게 알아챈다 — 그동안은 호출마다 타임아웃을 기다린다
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.TIME_BASED)
                .slidingWindowSize((int) Math.max(1, properties.slidingWindow().toSeconds()))
                .waitDurationInOpenState(properties.waitInOpenState())
                .permittedNumberOfCallsInHalfOpenState(3)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .recordExceptions(DataAccessException.class) // Redis 연결 실패·타임아웃만 센다
                .build());
        this.breaker = registry.circuitBreaker("redis");
        // resilience4j.circuitbreaker.state / .failure.rate / .calls / .not.permitted.calls {name=redis}
        // 운영 경보는 "state{state=open} == 1 이 N초 이상"과 not.permitted.calls 증가율로 건다
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(registry).bindTo(meterRegistry);
        // 복구 후 지울 키가 쌓이는 동안 = 캐시가 DB와 어긋나 있을 수 있는 키의 수
        Gauge.builder("newsfeed.redis.pending.invalidations", pendingInvalidations, Set::size)
                .description("Redis 장애 중 갱신을 놓쳐 복구 후 삭제를 기다리는 캐시 키 수")
                .register(meterRegistry);
        // 왜 열렸는지 남긴다 — 연결 실패, 명령 타임아웃, 커넥션 풀 고갈은 대응이 전부 다르다
        breaker.getEventPublisher().onError(e -> lastError = e.getThrowable());
        breaker.getEventPublisher().onStateTransition(e -> {
            Throwable cause = lastError;
            log.warn("Redis 서킷 {} → {} (직전 실패: {})", e.getStateTransition().getFromState(),
                    e.getStateTransition().getToState(), cause == null ? "없음" : rootCause(cause));
        });
    }

    public <T> T read(Supplier<T> operation, T fallback) {
        try {
            return call(operation);
        } catch (CacheUnavailableException e) {
            return fallback;
        }
    }

    public void fill(Runnable operation) {
        try {
            call(() -> {
                operation.run();
                return null;
            });
        } catch (CacheUnavailableException ignored) {
            // 채우지 못한 캐시는 다음 조회가 다시 채운다
        }
    }

    public void update(Runnable operation, Collection<String> affectedKeys) {
        try {
            call(() -> {
                operation.run();
                return null;
            });
        } catch (CacheUnavailableException e) {
            rememberForInvalidation(affectedKeys);
        }
    }

    public <T> T require(Supplier<T> operation) {
        return call(operation);
    }

    public boolean isOpen() {
        return breaker.getState() == CircuitBreaker.State.OPEN;
    }

    int pendingInvalidationCount() {
        return pendingInvalidations.size();
    }

    /**
     * Redis가 돌아오면 갱신을 놓친 키를 지운다. 지워진 캐시는 다음 조회 때 DB 값으로 다시 채워진다.
     *
     * <p>CLOSED뿐 아니라 HALF_OPEN에서도 시도한다. HALF_OPEN은 시험 호출이 성공해야 닫히는데, 요청이 없으면
     * 영영 닫히지 않아 정리도 영영 미뤄진다. 또 HALF_OPEN의 시험 조회가 정리 전의 낡은 캐시를 읽을 수 있다.
     * 이 DEL 호출 자체가 시험 호출 역할을 하므로, 정리가 서킷을 닫는 계기도 된다.
     */
    @Scheduled(fixedDelay = 1_000)
    void drainPendingInvalidations() {
        if (pendingInvalidations.isEmpty() || breaker.getState() == CircuitBreaker.State.OPEN) {
            return;
        }
        List<String> batch = new ArrayList<>(DRAIN_BATCH);
        Iterator<String> it = pendingInvalidations.iterator();
        while (it.hasNext() && batch.size() < DRAIN_BATCH) {
            batch.add(it.next());
        }
        try {
            call(() -> redisTemplate.delete(batch));
            batch.forEach(pendingInvalidations::remove);
            log.info("Redis 복구 후 갱신을 놓친 캐시 {}개 삭제 (남은 {}개)", batch.size(), pendingInvalidations.size());
        } catch (CacheUnavailableException ignored) {
            // 다음 주기에 다시 시도한다
        }
    }

    private void rememberForInvalidation(Collection<String> keys) {
        if (pendingInvalidations.size() + keys.size() > maxPendingInvalidations) {
            log.warn("갱신을 놓친 캐시 키가 상한({})을 넘어 일부는 TTL 만료에 맡긴다", maxPendingInvalidations);
            return;
        }
        pendingInvalidations.addAll(keys);
    }

    private static String rootCause(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return t.getClass().getSimpleName() + " / " + root.getClass().getName() + ": " + root.getMessage();
    }

    private <T> T call(Supplier<T> operation) {
        try {
            return breaker.executeSupplier(operation);
        } catch (CallNotPermittedException e) {
            throw new CacheUnavailableException("Redis 서킷 열림", e);
        } catch (DataAccessException e) {
            throw new CacheUnavailableException("Redis 호출 실패: " + e.getMessage(), e);
        }
    }
}

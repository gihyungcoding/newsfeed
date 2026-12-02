package com.newsfeed.common.cache;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    public RedisGuard(StringRedisTemplate redisTemplate, RedisGuardProperties properties) {
        this.redisTemplate = redisTemplate;
        this.maxPendingInvalidations = properties.maxPendingInvalidations();
        this.breaker = CircuitBreaker.of("redis", CircuitBreakerConfig.custom()
                .failureRateThreshold(50)
                .minimumNumberOfCalls(properties.minimumCalls())
                .slidingWindowSize(Math.max(properties.minimumCalls(), 20))
                .waitDurationInOpenState(properties.waitInOpenState())
                .permittedNumberOfCallsInHalfOpenState(3)
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .recordExceptions(DataAccessException.class) // Redis 연결 실패·타임아웃만 센다
                .build());
        breaker.getEventPublisher().onStateTransition(e ->
                log.warn("Redis 서킷 {} → {}", e.getStateTransition().getFromState(), e.getStateTransition().getToState()));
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

    /** Redis가 돌아오면 갱신을 놓친 키를 지운다. 지워진 캐시는 다음 조회 때 DB 값으로 다시 채워진다. */
    @Scheduled(fixedDelay = 1_000)
    void drainPendingInvalidations() {
        if (pendingInvalidations.isEmpty() || breaker.getState() != CircuitBreaker.State.CLOSED) {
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

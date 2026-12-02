package com.newsfeed.common.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param waitInOpenState      서킷이 열린 뒤 Redis를 다시 시도하기까지 기다리는 시간
 * @param minimumCalls         실패율을 판단하기 전에 모을 최소 호출 수
 * @param maxPendingInvalidations 복구 후 지울 키를 기억하는 상한 — 넘치면 TTL에 맡긴다
 */
@ConfigurationProperties("newsfeed.redis.guard")
public record RedisGuardProperties(Duration waitInOpenState, int minimumCalls, int maxPendingInvalidations) {
}

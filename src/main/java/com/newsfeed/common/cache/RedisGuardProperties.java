package com.newsfeed.common.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param waitInOpenState      서킷이 열린 뒤 Redis를 다시 시도하기까지 기다리는 시간
 * @param minimumCalls         실패율을 판단하기 전에 창 안에 모일 최소 호출 수
 * @param maxPendingInvalidations 복구 후 지울 키를 기억하는 상한 — 넘치면 TTL에 맡긴다
 * @param slidingWindow        실패율을 계산하는 시간 창(초 단위). 호출 건수가 아니라 시간으로 잡아야 트래픽이 늘어도
 *                             창이 짧아지지 않는다 — 순간 정지와 장애를 가르는 기준이자, 장애를 알아차리는 데 걸리는 시간의 상한
 */
@ConfigurationProperties("newsfeed.redis.guard")
public record RedisGuardProperties(Duration waitInOpenState, int minimumCalls, int maxPendingInvalidations,
                                   Duration slidingWindow) {
}

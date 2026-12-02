package com.newsfeed.common.outbox;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param pollInterval 미발행 이벤트를 확인하는 주기 — 발행 지연의 상한에 가깝다
 * @param batchSize    한 번에 발행하는 최대 행 수
 * @param sendTimeout  배치 전체의 브로커 응답 대기 상한
 */
@ConfigurationProperties("newsfeed.outbox")
public record OutboxProperties(Duration pollInterval, int batchSize, Duration sendTimeout) {
}

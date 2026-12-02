package com.newsfeed.common.idempotency;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param retention     키 보관 기간 — 클라이언트의 재시도 구간보다 길어야 한다. 지난 키로 온 재시도는 새 요청으로 처리된다
 * @param purgeInterval 만료된 키를 지우는 주기
 */
@ConfigurationProperties("newsfeed.idempotency")
public record IdempotencyProperties(Duration retention, Duration purgeInterval) {
}

package com.newsfeed.fanout.adapter.in.messaging;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** newsfeed.fanout.infra-retry.* — 피드 캐시 장애 중 팬아웃 재시도 간격(횟수 제한 없음). */
@ConfigurationProperties(prefix = "newsfeed.fanout.infra-retry")
record FanoutInfraRetryProperties(Duration initialInterval, Duration maxInterval) {
}

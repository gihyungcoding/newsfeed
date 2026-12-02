package com.newsfeed.common.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** outbox 릴레이(OutboxRelay)의 주기 실행용. */
@Configuration
@EnableScheduling
class SchedulingConfig {
}

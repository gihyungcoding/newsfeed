package com.newsfeed.common.messaging.deadletter;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * @param maxReplays    한 메시지를 재처리하는 최대 횟수. 넘으면 원래 토픽으로 보내지 않고 보류한다 —
 *                      원인이 고쳐지지 않은 메시지가 DLT와 원래 토픽을 끝없이 오가지 않게 한다
 * @param replayTimeout 재처리 한 번의 실행 시간 상한. 넘으면 처리한 데까지 기록하고 멈춘다
 */
@ConfigurationProperties("newsfeed.dead-letter")
public record DeadLetterProperties(int maxReplays, Duration replayTimeout) {
}

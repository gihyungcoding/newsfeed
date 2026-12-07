package com.newsfeed.common.messaging.deadletter;

import org.springframework.boot.actuate.endpoint.InvalidEndpointRequestException;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 관리 포트의 {@code /actuator/deadletters}. 앱 포트에는 없다 — 관리 포트는 내부망에만 연다.
 *
 * <ul>
 *   <li>{@code GET /actuator/deadletters}: 토픽별로 남은 수와 가장 오래된 메시지(원인 예외 포함)</li>
 *   <li>{@code POST /actuator/deadletters/{topic}} {@code {"max": N}}: 최대 N개를 원래 토픽으로 되돌린다</li>
 * </ul>
 */
@Component
@Endpoint(id = "deadletters")
class DeadLetterEndpoint {

    private static final int SAMPLE_SIZE = 10;

    private final DeadLetterReplayer replayer;

    DeadLetterEndpoint(DeadLetterReplayer replayer) {
        this.replayer = replayer;
    }

    @ReadOperation
    List<DeadLetterReplayer.Pending> pending() {
        return DeadLetterReplayer.REPLAYABLE.stream().sorted().map(topic -> replayer.pending(topic, SAMPLE_SIZE)).toList();
    }

    @WriteOperation
    DeadLetterReplayer.ReplayResult replay(@Selector String topic, int max) {
        if (max <= 0) {
            throw new InvalidEndpointRequestException("max는 1 이상이어야 합니다", "max must be positive");
        }
        try {
            return replayer.replay(topic, max);
        } catch (IllegalArgumentException e) {
            throw new InvalidEndpointRequestException(e.getMessage(), e.getMessage());
        }
    }
}

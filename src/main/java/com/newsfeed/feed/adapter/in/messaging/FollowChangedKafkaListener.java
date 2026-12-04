package com.newsfeed.feed.adapter.in.messaging;

import com.newsfeed.common.messaging.Topics;
import com.newsfeed.feed.application.port.in.InvalidateFeedUseCase;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/** 팔로우 변경 → 그 사용자의 피드 무효화. 중복·순서 역전에도 결과가 같다(글을 넣고 빼지 않고 지우기만 한다). */
@Component
class FollowChangedKafkaListener {

    private final InvalidateFeedUseCase invalidateFeedUseCase;
    private final ObjectMapper objectMapper;

    FollowChangedKafkaListener(InvalidateFeedUseCase invalidateFeedUseCase, ObjectMapper objectMapper) {
        this.invalidateFeedUseCase = invalidateFeedUseCase;
        this.objectMapper = objectMapper;
    }

    @KafkaListener(topics = Topics.FOLLOW_CHANGED, groupId = "newsfeed-feed")
    void onMessage(String payload) {
        invalidateFeedUseCase.invalidate(objectMapper.readValue(payload, FollowChangedMessage.class).followerId());
    }
}

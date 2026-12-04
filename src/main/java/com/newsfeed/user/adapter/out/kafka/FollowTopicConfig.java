package com.newsfeed.user.adapter.out.kafka;

import com.newsfeed.common.messaging.Topics;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
class FollowTopicConfig {

    @Bean
    NewTopic followChangedTopic() {
        return TopicBuilder.name(Topics.FOLLOW_CHANGED).partitions(3).replicas(1).build();
    }
}

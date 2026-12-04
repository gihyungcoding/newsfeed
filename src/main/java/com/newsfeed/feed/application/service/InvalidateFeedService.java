package com.newsfeed.feed.application.service;

import com.newsfeed.feed.application.port.in.InvalidateFeedUseCase;
import com.newsfeed.feed.application.port.out.FeedCachePort;
import org.springframework.stereotype.Service;

@Service
public class InvalidateFeedService implements InvalidateFeedUseCase {

    private final FeedCachePort feedCachePort;

    public InvalidateFeedService(FeedCachePort feedCachePort) {
        this.feedCachePort = feedCachePort;
    }

    @Override
    public void invalidate(long userId) {
        feedCachePort.invalidate(userId);
    }
}

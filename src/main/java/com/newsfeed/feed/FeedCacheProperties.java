package com.newsfeed.feed;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * newsfeed.feed.* — 피드 캐시 정책(TTL, 상한). 콜드 스타트 재구성 시 DB에서 몇 건을 읽어 채울지와
 * TTL을 정한다. fanout 컨텍스트도 같은 키에 바인딩하는 자신의 레코드를 갖는다 — 두 컨텍스트가
 * 반드시 같은 값을 봐야 하지만, 컨텍스트 간에는 클래스를 공유하지 않는다.
 */
@ConfigurationProperties(prefix = "newsfeed.feed")
public record FeedCacheProperties(int cacheTtlDays, int maxSize) {
}

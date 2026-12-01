package com.newsfeed.fanout.adapter.out.redis;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * newsfeed.feed.* — 피드 캐시 자체의 정책(TTL, 상한). fanout(쓰기)과 feed 컨텍스트의 재구성(읽기 시
 * 채우기)이 반드시 같은 값을 써야 하므로 fanout 네임스페이스가 아니라 "feed" 네임스페이스에 둔다.
 * feed 컨텍스트는 같은 키에 바인딩하는 자신의 레코드를 따로 갖는다 (컨텍스트 간 클래스 공유 금지).
 */
@ConfigurationProperties(prefix = "newsfeed.feed")
record FeedCacheProperties(int cacheTtlDays, int maxSize) {
}

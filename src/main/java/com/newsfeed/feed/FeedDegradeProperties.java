package com.newsfeed.feed;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * newsfeed.feed.degrade.* — 피드 캐시를 쓸 수 없을 때의 대체 동작.
 *
 * @param dbFallbackConcurrency DB에서 피드를 직접 조립하는 요청의 동시 실행 상한. 넘치면 503.
 *                              DB 커넥션 풀보다 충분히 작게 둬서, 피드 때문에 글 작성 같은 쓰기가 막히지 않게 한다
 */
@ConfigurationProperties(prefix = "newsfeed.feed.degrade")
public record FeedDegradeProperties(int dbFallbackConcurrency) {
}

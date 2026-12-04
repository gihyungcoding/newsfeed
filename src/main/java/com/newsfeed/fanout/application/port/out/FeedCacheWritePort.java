package com.newsfeed.fanout.application.port.out;

import java.util.List;

/**
 * 뉴스피드 캐시(feed:{userId})에 대한 팬아웃 워커의 쓰기 전용 포트.
 * feed 컨텍스트는 같은 Redis 키를 읽기 전용 포트로 별도로 정의한다 —
 * 컨텍스트마다 자신에게 필요한 연산만 보는 포트를 갖는 것이 인터페이스 분리 원칙이다.
 */
public interface FeedCacheWritePort {

    /**
     * 배치 전체를 Redis 왕복 1번으로 처리한다 (docs/03-detailed-design.md §3.3).
     * 피드 캐시가 이미 있는 팔로워에게만 추가한다 — 없는 피드는 조회 시점에 재구성된다.
     * 피드가 없는데 재구성이 진행 중일 수 있는 팔로워에게는 건너뛰었다는 사실을 알려, 그 재구성이 이 글을 놓치지 않게 한다.
     */
    void pushToFeeds(List<Long> followerIds, long postId, long createdAtEpochMillis);
}

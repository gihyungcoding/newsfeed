package com.newsfeed.user.application.port.out;

/**
 * 팔로잉 목록 캐시 (following:{userId}, Redis Set). 캐시 분류상 멤버십.
 * 현재는 무효화만 구현되어 있다 — 피드 조회의 celebrity 필터링은 아직 DB 조인으로 처리한다.
 */
public interface FollowingCachePort {

    /** 팔로우 관계가 바뀌면 목록 캐시를 무효화한다. 다음 조회 때 DB에서 재적재된다. */
    void evict(long userId);
}

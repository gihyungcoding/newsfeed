package com.newsfeed.user.application.port.out;

import java.util.List;
import java.util.Optional;

/**
 * "내가 팔로우한 사람 중 celebrity" 조회 결과 캐시 (celebrity-followees:{userId}).
 *
 * <p>피드 조회마다 follows ⋈ users 조인을 실행하던 것을 대신한다. 결과는 빈 목록인 경우가 흔하므로
 * Redis Set이 아니라 문자열로 저장한다 — Set은 비어 있을 수 없어 "celebrity를 팔로우하지 않음"을
 * 캐싱하지 못한다 (docs/case-studies/03의 post-likers와 같은 함정).
 */
public interface CelebrityFolloweesCachePort {

    /** 같은 threshold로 저장된 결과가 있을 때만 반환한다. 빈 목록도 유효한 hit다. */
    Optional<List<Long>> find(long userId, int celebrityThreshold);

    void save(long userId, int celebrityThreshold, List<Long> celebrityIds);

    /** 내 팔로우 관계가 바뀌면 무효화한다. */
    void evict(long userId);
}

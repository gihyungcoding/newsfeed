package com.newsfeed.user.application.port.out;

import java.util.List;

/** 팔로우 관계 영속성 아웃바운드 포트. */
public interface FollowRepositoryPort {

    boolean exists(long followerId, long followeeId);

    void insert(long followerId, long followeeId);

    /** @return 실제로 삭제됐으면 true (멱등 언팔로우 판정에 사용) */
    boolean delete(long followerId, long followeeId);

    /** followerId 오름차순 페이지 조회. idx_follows_followee(followee_id, follower_id) 인덱스를 탄다. */
    List<Long> findFollowerIds(long followeeId, Long afterFollowerId, int limit);

    /** followerId가 팔로우하는 사용자 ID 전체. follows PK(follower_id, followee_id)의 앞부분으로 범위 조회한다. */
    List<Long> findFollowingIds(long followerId);

    /** followerId가 팔로우하는 대상 중 팔로워 수가 threshold를 넘는 사람들의 ID. */
    List<Long> findCelebrityFolloweeIds(long followerId, int celebrityThreshold);
}

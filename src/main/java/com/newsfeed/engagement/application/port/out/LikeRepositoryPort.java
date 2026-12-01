package com.newsfeed.engagement.application.port.out;

import java.util.Collection;
import java.util.Set;

/** 좋아요 관계 영속성 아웃바운드 포트. user 컨텍스트의 FollowRepositoryPort와 같은 모양. */
public interface LikeRepositoryPort {

    boolean exists(long postId, long userId);

    /** postIds 중 userId가 좋아요한 것만 돌려준다 — PK(post_id, user_id) 점 조회를 쿼리 하나로 묶는다. */
    Set<Long> findLikedPostIds(long userId, Collection<Long> postIds);

    void insert(long postId, long userId);

    /** @return 실제로 삭제됐으면 true (멱등 취소 판정에 사용) */
    boolean delete(long postId, long userId);
}

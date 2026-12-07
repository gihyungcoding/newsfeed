package com.newsfeed.engagement.adapter.out.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

interface LikeJpaRepository extends JpaRepository<LikeJpaEntity, LikeJpaEntity.LikeId> {

    boolean existsById_PostIdAndId_UserId(long postId, long userId);

    // 파생 삭제는 엔티티를 읽은 뒤 지워, 동시 취소에 낙관적 락 예외가 난다 — FollowJpaRepository.deleteFollow와 같다
    @Modifying
    @Query("delete from LikeJpaEntity l where l.id.postId = :postId and l.id.userId = :userId")
    int deleteLike(@Param("postId") long postId, @Param("userId") long userId);

    @Query("select l.id.postId from LikeJpaEntity l where l.id.userId = :userId and l.id.postId in :postIds")
    List<Long> findLikedPostIds(@Param("userId") long userId, @Param("postIds") Collection<Long> postIds);
}

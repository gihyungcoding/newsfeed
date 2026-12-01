package com.newsfeed.engagement.adapter.out.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

interface LikeJpaRepository extends JpaRepository<LikeJpaEntity, LikeJpaEntity.LikeId> {

    boolean existsById_PostIdAndId_UserId(long postId, long userId);

    long deleteById_PostIdAndId_UserId(long postId, long userId);

    @Query("select l.id.postId from LikeJpaEntity l where l.id.userId = :userId and l.id.postId in :postIds")
    List<Long> findLikedPostIds(@Param("userId") long userId, @Param("postIds") Collection<Long> postIds);
}

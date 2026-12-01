package com.newsfeed.engagement.adapter.out.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

interface ReplyJpaRepository extends JpaRepository<ReplyJpaEntity, Long> {

    // keyset 페이지네이션 (created_at, id). idx_replies_post_created_id(post_id, created_at, id)를
    // 역방향으로 스캔한다 (V2). post 컨텍스트의 PostJpaRepository.findByAuthor와 같은 규칙.
    @Query("select r from ReplyJpaEntity r where r.postId = :postId "
            + "and (:cursorAt is null or r.createdAt < :cursorAt "
            + "     or (r.createdAt = :cursorAt and r.id < :cursorId)) "
            + "order by r.createdAt desc, r.id desc")
    List<ReplyJpaEntity> findByPost(@Param("postId") long postId,
                                    @Param("cursorAt") Instant cursorAt,
                                    @Param("cursorId") Long cursorId,
                                    Pageable pageable);
}

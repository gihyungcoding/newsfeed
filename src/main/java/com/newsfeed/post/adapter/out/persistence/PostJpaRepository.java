package com.newsfeed.post.adapter.out.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

interface PostJpaRepository extends JpaRepository<PostJpaEntity, Long> {

    // keyset 페이지네이션: 정렬 키 (created_at, id)가 고유하므로 같은 밀리초 묶음의 중간에서 끊겨도
    // 누락·중복이 없다. idx_posts_author_created_id(author_id, created_at, id)를 역방향으로 스캔한다 (V2).
    @Query("select p from PostJpaEntity p where p.authorId = :authorId "
            + "and (:cursorAt is null or p.createdAt < :cursorAt "
            + "     or (p.createdAt = :cursorAt and p.id < :cursorId)) "
            + "order by p.createdAt desc, p.id desc")
    List<PostJpaEntity> findByAuthor(@Param("authorId") long authorId,
                                     @Param("cursorAt") Instant cursorAt,
                                     @Param("cursorId") Long cursorId,
                                     Pageable pageable);

    // 작성자 수가 많으면 IN 범위들을 합쳐 정렬해야 하므로(filesort) limit으로 상한을 둔다.
    // 콜드 스타트에서만 실행되는 경로라 피드 조회 핫패스에는 영향이 없다.
    @Query("select p from PostJpaEntity p where p.authorId in :authorIds order by p.createdAt desc, p.id desc")
    List<PostJpaEntity> findRecentByAuthors(@Param("authorIds") List<Long> authorIds, Pageable pageable);

    // 피드 캐시를 쓸 수 없을 때의 대체 조회(fanout-on-read). 위와 같은 filesort 비용이 있어 호출 측이
    // 동시 실행 수를 제한한다.
    @Query("select p from PostJpaEntity p where p.authorId in :authorIds "
            + "and (p.createdAt < :cursorAt or (p.createdAt = :cursorAt and p.id < :cursorId)) "
            + "order by p.createdAt desc, p.id desc")
    List<PostJpaEntity> findRecentByAuthorsBefore(@Param("authorIds") List<Long> authorIds,
                                                  @Param("cursorAt") Instant cursorAt,
                                                  @Param("cursorId") long cursorId,
                                                  Pageable pageable);

    @Modifying
    @Query("update PostJpaEntity p set p.likeCount = p.likeCount + :delta where p.id = :postId")
    int incrementLikeCount(@Param("postId") long postId, @Param("delta") int delta);

    @Modifying
    @Query("update PostJpaEntity p set p.replyCount = p.replyCount + :delta where p.id = :postId")
    int incrementReplyCount(@Param("postId") long postId, @Param("delta") int delta);
}

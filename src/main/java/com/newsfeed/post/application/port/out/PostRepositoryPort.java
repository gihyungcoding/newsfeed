package com.newsfeed.post.application.port.out;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.post.domain.Post;
import com.newsfeed.post.domain.PostCounts;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface PostRepositoryPort {

    Post save(Post post);

    Optional<Post> findById(long postId);

    /** authorId의 포스트를 (작성시각, id) 역순으로, cursor가 있으면 그 뒤의 것만 페이지 조회. */
    List<Post> findByAuthor(long authorId, Cursor cursor, int size);

    /** 여러 작성자의 포스트를 작성시각 역순으로 최대 limit개 (피드 재구성용). */
    List<Post> findRecentByAuthors(List<Long> authorIds, int limit);

    /** 여러 작성자의 포스트 중 cursor 뒤의 것을 (작성시각, id) 역순으로 최대 limit개. */
    List<Post> findRecentByAuthors(List<Long> authorIds, Cursor cursor, int limit);

    /** 캐시 miss로 남은 ID들만 한 번의 IN 쿼리로 조회한다 (건별 findById 반복을 피한다). 삭제된 글은 빠진다. */
    List<Post> findAllByIds(List<Long> postIds);

    /** 삭제 여부와 관계없이 작성자를 찾는다 (삭제 권한 확인용). */
    Optional<Long> findAuthorId(long postId);

    /** 삭제 표시. 이미 삭제된 글이면 false. */
    boolean markDeleted(long postId, Instant at);

    /** 여러 포스트의 횟수를 한 번의 IN 쿼리로 조회한다. 없는 id는 결과 Map에 없다. */
    Map<Long, PostCounts> findCountsByIds(List<Long> postIds);

    /** posts.like_count를 원자적으로 증감한다 (UPDATE ... SET x = x + delta). */
    /** 살아 있는 글이면 행을 배타 잠금하고 true. */
    boolean lockLive(long postId);

    void incrementLikeCount(long postId, int delta);

    void incrementReplyCount(long postId, int delta);
}

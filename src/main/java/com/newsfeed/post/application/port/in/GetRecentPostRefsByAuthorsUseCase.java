package com.newsfeed.post.application.port.in;

import com.newsfeed.common.pagination.Cursor;

import java.util.List;

/**
 * 여러 작성자의 최근 포스트를 작성시각 역순으로 최대 limit개, 참조(postId + 작성시각)만 반환한다.
 * feed 컨텍스트가 피드 캐시를 DB에서 재구성할 때 쓴다 — 피드 캐시에는 ID와 시각만 들어가므로
 * 본문은 읽지 않는다.
 */
public interface GetRecentPostRefsByAuthorsUseCase {

    List<PostRef> recentByAuthors(List<Long> authorIds, int limit);

    /** cursor 뒤의 것만. 피드 캐시를 쓸 수 없을 때 피드를 DB에서 직접 조립하는 데 쓴다. */
    List<PostRef> recentByAuthors(List<Long> authorIds, Cursor cursor, int limit);
}

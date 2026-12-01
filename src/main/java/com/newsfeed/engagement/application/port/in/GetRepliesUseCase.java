package com.newsfeed.engagement.application.port.in;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.domain.Reply;

import java.util.List;

/** 포스트의 답글을 (작성시각, id) 역순 커서로 조회한다. */
public interface GetRepliesUseCase {

    PagedReplies list(long postId, Cursor cursor, int size);

    record PagedReplies(List<Reply> items, Cursor nextCursor) {
    }
}

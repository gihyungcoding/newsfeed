package com.newsfeed.post.application.port.in;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.post.domain.Post;

import java.util.List;

/** 특정 작성자의 포스트를 (작성시각, id) 역순 커서로 조회한다. */
public interface GetUserPostsUseCase {

    PagedPosts list(long authorId, Cursor cursor, int size);

    record PagedPosts(List<Post> items, Cursor nextCursor) {
    }
}

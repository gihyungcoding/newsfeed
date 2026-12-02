package com.newsfeed.post.application.port.in;

public interface DeletePostUseCase {

    /** 작성자만 삭제할 수 있다. 이미 삭제된 글을 다시 삭제해도 같은 결과다(멱등). */
    void delete(long postId, long requesterId);
}

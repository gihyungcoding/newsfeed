package com.newsfeed.post.application.port.in;

import com.newsfeed.post.domain.Post;

public interface CreatePostUseCase {

    Post create(Command command);

    /** @param idempotencyKey 클라이언트가 보낸 Idempotency-Key. 없으면(null) 매번 새로 만든다 */
    record Command(long authorId, String content, String idempotencyKey) {
        public Command(long authorId, String content) {
            this(authorId, content, null);
        }
    }
}

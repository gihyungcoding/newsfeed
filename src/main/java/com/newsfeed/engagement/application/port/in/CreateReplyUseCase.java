package com.newsfeed.engagement.application.port.in;

import com.newsfeed.engagement.domain.Reply;

public interface CreateReplyUseCase {

    Reply create(Command command);

    /** @param idempotencyKey 클라이언트가 보낸 Idempotency-Key. 없으면(null) 매번 새로 만든다 */
    record Command(long postId, long authorId, String content, String idempotencyKey) {
        public Command(long postId, long authorId, String content) {
            this(postId, authorId, content, null);
        }
    }
}

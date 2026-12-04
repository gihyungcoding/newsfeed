package com.newsfeed.post.domain.event;

/** 글이 삭제됐다. 커밋 후 본문 캐시에 삭제 표시를 남기고 작성자별 캐시에서 뺀다. */
public record PostDeletedEvent(long postId, long authorId) {
}

package com.newsfeed.post.application.port.in;

/**
 * 포스트 참조 — 정렬과 병합에 필요한 최소 정보(postId, 작성시각)만 담는다.
 * 피드는 참조만으로 병합·절단한 뒤, 실제로 반환할 포스트에만 본문·횟수를 조립한다(늦은 조립).
 */
public record PostRef(long postId, long createdAtEpochMillis) {
}

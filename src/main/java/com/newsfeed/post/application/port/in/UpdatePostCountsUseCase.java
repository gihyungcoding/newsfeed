package com.newsfeed.post.application.port.in;

/**
 * post의 좋아요/답글 횟수를 증감한다. engagement 컨텍스트가 좋아요/답글을 처리할 때
 * post의 도메인 데이터(posts.like_count/reply_count, cnt:post 캐시)를 직접 건드리지 않고
 * 이 유스케이스만 호출한다 — fanout이 user의 카운트를 port.in으로만 조회하는 것과 같은 경계 원칙을
 * 쓰기 방향에도 적용한 것이다.
 *
 * <p>이 메서드는 별도 트랜잭션을 열지 않는다(전파 기본값 REQUIRED) — 호출자(engagement)의
 * 트랜잭션에 그대로 참여해, "좋아요 행 삽입"과 "횟수 증가"가 원자적으로 함께 커밋되거나
 * 함께 롤백된다.
 */
public interface UpdatePostCountsUseCase {

    /**
     * 살아 있는 글이면 그 행을 배타 잠금(SELECT ... FOR UPDATE)하고 true를 돌려준다.
     * 횟수를 바꿀 트랜잭션은 좋아요·답글 행을 쓰기 전에 이것을 먼저 부른다.
     * 자식 행 INSERT의 외래 키 검사가 글 행에 공유 잠금을 걸고, 뒤이은 횟수 UPDATE가 배타 잠금을 요구해서,
     * 같은 글에 동시에 쓰는 두 트랜잭션이 서로의 업그레이드를 기다리는 데드락을 막는다 (docs/case-studies/15).
     */
    boolean lockLivePost(long postId);

    void incrementLikeCount(long postId, int delta);

    void incrementReplyCount(long postId, int delta);
}

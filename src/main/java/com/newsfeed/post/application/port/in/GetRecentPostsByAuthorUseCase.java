package com.newsfeed.post.application.port.in;

import java.util.List;

/**
 * 작성자의 최근 포스트 참조를 pull한다 — 하이브리드 팬아웃에서 celebrity의 포스트를 조회 시점에
 * 가져오는 경로(fanout-on-read)에 쓰인다 (docs/03-detailed-design.md §3.4).
 *
 * <p>본문·횟수가 아니라 참조만 돌려준다. celebrity 여러 명의 최근 글을 모두 조립한 뒤 병합하면
 * 대부분을 버리게 되므로, 호출자가 참조로 먼저 병합·절단하고 남은 것만 조립하게 한다.
 */
public interface GetRecentPostsByAuthorUseCase {

    List<PostRef> recent(long authorId, int limit);
}

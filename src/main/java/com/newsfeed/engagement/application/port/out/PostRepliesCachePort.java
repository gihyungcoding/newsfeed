package com.newsfeed.engagement.application.port.out;

import java.util.List;

/**
 * 포스트별 최근 답글 캐시 (post-replies:{postId}, Redis Sorted Set). 캐시 분류상 시간순 인덱스.
 * post 컨텍스트의 AuthorPostsCachePort와 같은 패턴 — "최근 {@link #CAPACITY}개"만 담당하고,
 * 그보다 깊은 페이지네이션은 호출자가 DB로 처리한다.
 *
 * <p>완전성 규칙: 새 답글은 키가 있을 때만 추가하고, 콜드 스타트 재구성은 키가 없을 때만
 * {@link #CAPACITY}만큼 채운다. 재구성은 DB를 읽기 전에 {@link #beginFill}을 부른다 (자세한 이유는 AuthorPostsCachePort 참고).
 */
public interface PostRepliesCachePort {

    int CAPACITY = 100;

    void pushIfPresent(long postId, long replyId, long createdAtEpochMillis);

    /** 재구성을 시작한다 — DB를 읽기 전에 부른다. Redis를 쓸 수 없으면 null — 그때는 채우지 않는다. */
    String beginFill(long postId);

    /** 키가 없고, token을 받은 뒤 건너뛴 추가가 없을 때만 채운다. */
    void fillIfAbsent(long postId, String token, List<Entry> entries);

    /** 캐시가 없으면(콜드 스타트) 빈 목록을 반환한다 — 호출자가 DB로 fallback한다. */
    List<Long> recentReplyIds(long postId, int limit);

    record Entry(long replyId, long createdAtEpochMillis) {
    }
}

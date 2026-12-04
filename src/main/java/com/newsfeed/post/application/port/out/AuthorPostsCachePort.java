package com.newsfeed.post.application.port.out;

import java.util.List;

/**
 * 작성자별 최근 포스트 캐시 (author-posts:{authorId}, Sorted Set). 캐시 분류상 시간순 인덱스.
 * celebrity의 포스트를 조회 시점에 pull하는 경로(fanout-on-read)가 매번 DB를 치지 않게 한다
 * (docs/03-detailed-design.md §3.2, §3.4).
 *
 * <p>완전성 규칙: 캐시가 있으면 그 작성자의 최근 포스트를 최대 {@link #CAPACITY}개까지 빠짐없이
 * 담고 있어야 한다. 그래서 새 글은 {@link #pushIfPresent 키가 있을 때만} 추가하고, 콜드 스타트
 * 재구성은 요청 크기가 아니라 {@link #CAPACITY}만큼 {@link #fillIfAbsent 키가 없을 때만} 채운다.
 * 재구성은 DB를 읽기 전에 {@link #beginFill}을 불러, 그 사이에 건너뛴 추가가 있으면 채우지 않는다.
 */
public interface AuthorPostsCachePort {

    /** 캐시가 보관하는 최대 개수. 이보다 큰 요청은 캐시로 답할 수 없다. */
    int CAPACITY = 100;

    void pushIfPresent(long authorId, long postId, long createdAtEpochMillis);

    /**
     * 재구성을 시작한다 — DB를 읽기 <b>전에</b> 부른다. 돌려받은 토큰을 {@link #fillIfAbsent}에 넘긴다.
     * Redis를 쓸 수 없으면 null — 그때는 채우지 않는다.
     */
    String beginFill(long authorId);

    /** 키가 없고, token을 받은 뒤 건너뛴 추가가 없을 때만 채운다. 채우지 못해도 다음 조회가 다시 재구성한다. */
    void fillIfAbsent(long authorId, String token, List<Entry> entries);

    /** 최근 항목(postId, 작성시각) 최대 limit개. 캐시가 없으면(콜드 스타트) 빈 목록 — 호출자가 DB로 fallback한다. */
    List<Entry> recentEntries(long authorId, int limit);

    /** 삭제된 글을 뺀다. celebrity pull의 원천이라 남겨 두면 매 조회마다 본문 조회까지 가서야 걸러진다. */
    void remove(long authorId, long postId);

    record Entry(long postId, long createdAtEpochMillis) {
    }
}

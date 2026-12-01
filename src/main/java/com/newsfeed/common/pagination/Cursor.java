package com.newsfeed.common.pagination;

import com.newsfeed.common.error.ApiException;

import java.time.Instant;

/**
 * 최신순 목록의 커서 페이지네이션 위치 — (작성시각, id).
 *
 * <p>작성시각만으로는 정렬 키가 고유하지 않다. 같은 밀리초에 작성된 항목들의 중간에서 페이지가 끊기면
 * "작성시각 &lt; 커서" 조건이 나머지를 통째로 건너뛴다. 그래서 정렬을 (작성시각 desc, id desc)로
 * 고정하고 커서도 두 값을 함께 담는다. id는 고유하므로 순서가 항상 전순서(total order)가 된다.
 *
 * <p>클라이언트에는 {@link #encode()}한 불투명 문자열로만 노출한다 — 내부 구성은 계약이 아니다.
 */
public record Cursor(long createdAtEpochMillis, long id) {

    private static final String SEPARATOR = "_";

    public static Cursor of(Instant createdAt, long id) {
        return new Cursor(createdAt.toEpochMilli(), id);
    }

    /** null이거나 비어 있으면 첫 페이지(null). 형식이 틀리면 400. */
    public static Cursor decode(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String[] parts = token.split(SEPARATOR, -1);
        try {
            if (parts.length != 2) {
                throw new NumberFormatException();
            }
            return new Cursor(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("INVALID_CURSOR", "커서 형식이 올바르지 않습니다: " + token);
        }
    }

    public String encode() {
        return createdAtEpochMillis + SEPARATOR + id;
    }

    public Instant createdAt() {
        return Instant.ofEpochMilli(createdAtEpochMillis);
    }

    /**
     * (작성시각, id)인 항목이 최신순 정렬에서 이 커서보다 뒤에 오는가 — 즉 다음 페이지 범위인가.
     * DB keyset 조건 {@code created_at < c OR (created_at = c AND id < cid)}와 같은 규칙이다.
     */
    public boolean isFollowedBy(long itemCreatedAtEpochMillis, long itemId) {
        return itemCreatedAtEpochMillis < createdAtEpochMillis
                || (itemCreatedAtEpochMillis == createdAtEpochMillis && itemId < id);
    }
}

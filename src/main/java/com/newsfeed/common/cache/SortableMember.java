package com.newsfeed.common.cache;

/**
 * Sorted Set 멤버로 쓰는 id의 인코딩. 19자리로 0을 채운다.
 *
 * <p>Redis Sorted Set은 score가 같으면 멤버를 바이트 사전순으로 정렬한다. id를 그대로 쓰면
 * "9"가 "10"보다 뒤에 와서 숫자 순서와 어긋나고, 같은 밀리초(같은 score) 항목들의 순서가
 * 커서의 tie-breaker(id)와 달라진다. 고정 폭으로 0을 채우면 사전순 = 숫자순이 된다.
 * long의 최댓값(9223372036854775807)이 19자리다.
 */
public final class SortableMember {

    private SortableMember() {
    }

    public static String encode(long id) {
        return String.format("%019d", id);
    }

    public static long decode(String member) {
        return Long.parseLong(member);
    }
}

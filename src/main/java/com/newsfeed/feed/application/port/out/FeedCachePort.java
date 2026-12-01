package com.newsfeed.feed.application.port.out;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.feed.domain.PushedPost;

import java.util.List;

/**
 * feed:{userId} 캐시에 대한 feed 컨텍스트의 포트. 조회와 콜드 스타트 재구성만 다룬다 —
 * 새 글의 push는 fanout 컨텍스트가 자신의 쓰기 포트로 한다 (컨텍스트마다 필요한 연산만 보는 포트).
 */
public interface FeedCachePort {

    /** (작성시각, postId) 역순으로 cursor 뒤의 것만 최대 size개. cursor가 null이면 처음부터. */
    List<PushedPost> readPushed(long userId, Cursor cursor, int size);

    /** 피드 캐시 키 자체가 있는지. 비어 보이는 것과 캐시가 없는 것(콜드 상태)을 구분하기 위해 쓴다. */
    boolean exists(long userId);

    /** 피드 캐시가 없을 때만 entries로 채운다. 그 사이 다른 요청이 채웠다면 덮어쓰지 않는다. */
    void fillIfAbsent(long userId, List<PushedPost> entries);
}

package com.newsfeed.engagement.application.port.out;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.domain.Reply;

import java.util.List;

public interface ReplyRepositoryPort {

    Reply save(Reply reply);

    /** postId의 답글을 (작성시각, id) 역순으로, cursor가 있으면 그 뒤의 것만 페이지 조회. */
    List<Reply> findByPost(long postId, Cursor cursor, int size);

    /** 캐시 hit로 얻은 ID들의 콘텐츠를 한 번의 IN 쿼리로 조회한다. */
    List<Reply> findAllByIds(List<Long> replyIds);
}

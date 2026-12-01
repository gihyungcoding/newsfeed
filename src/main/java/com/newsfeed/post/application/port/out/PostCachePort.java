package com.newsfeed.post.application.port.out;

import com.newsfeed.post.domain.Post;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** 포스트 콘텐츠 캐시 (post:{id}, look-aside). 여러 건은 한 번의 왕복으로 읽고 쓴다. */
public interface PostCachePort {

    /** 캐시에 있는 것만 담아 반환한다 — 없는 id는 결과 Map에 없다. */
    Map<Long, Post> findAll(Collection<Long> postIds);

    void save(Post post);

    void saveAll(List<Post> posts);
}

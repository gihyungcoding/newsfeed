package com.newsfeed.post.application.port.out;

import com.newsfeed.post.domain.Post;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 포스트 콘텐츠 캐시 (post:{id}, look-aside). 여러 건은 한 번의 왕복으로 읽고 쓴다. */
public interface PostCachePort {

    /**
     * found: 캐시에 있는 글, deleted: 삭제 표시가 남은 글(DB를 볼 필요 없이 "없는 글"로 확정).
     * 둘 다 아닌 id는 캐시 miss다.
     */
    Lookup findAll(Collection<Long> postIds);

    /**
     * 삭제 표시(tombstone)를 남긴다. 키를 지우지 않는 이유: 삭제 직전에 DB에서 읽은 요청이 삭제 후에
     * 본문을 채우면 지운 키가 되살아난다. 표시는 필드로 남으므로 그 채우기(HSET)가 덮어쓰지 못한다.
     */
    void markDeleted(long postId);

    void save(Post post);

    void saveAll(List<Post> posts);

    record Lookup(Map<Long, Post> found, Set<Long> deleted) {
        public static Lookup empty() {
            return new Lookup(Map.of(), Set.of());
        }
    }
}

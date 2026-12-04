package com.newsfeed.post.application.service;

import com.newsfeed.post.application.port.in.GetRecentPostsByAuthorUseCase;
import com.newsfeed.post.application.port.in.PostRef;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class GetRecentPostsByAuthorService implements GetRecentPostsByAuthorUseCase {

    private final AuthorPostsCachePort authorPostsCache;
    private final PostRepositoryPort postRepository;

    public GetRecentPostsByAuthorService(AuthorPostsCachePort authorPostsCache, PostRepositoryPort postRepository) {
        this.authorPostsCache = authorPostsCache;
        this.postRepository = postRepository;
    }

    @Override
    public List<PostRef> recent(long authorId, int limit) {
        if (limit <= AuthorPostsCachePort.CAPACITY) {
            List<AuthorPostsCachePort.Entry> cached = authorPostsCache.recentEntries(authorId, limit);
            if (!cached.isEmpty()) {
                return cached.stream().map(e -> new PostRef(e.postId(), e.createdAtEpochMillis())).toList();
            }
        }
        // 콜드 스타트(또는 캐시 용량을 넘는 요청): DB에서 읽는다.
        // 캐시는 요청 크기가 아니라 캐시 용량만큼 채운다 — 작은 요청으로 채운 캐시를 이후의 큰 요청이
        // 완전한 목록으로 믿으면 나머지 포스트가 사라진다.
        // 토큰은 DB를 읽기 전에 받는다 — 읽은 뒤 채우기 전에 쓴 글은 캐시 추가를 건너뛰므로, 그때는 채우지 않는다
        String token = authorPostsCache.beginFill(authorId);
        List<Post> fromDb = postRepository.findByAuthor(authorId, null, Math.max(limit, AuthorPostsCachePort.CAPACITY));
        authorPostsCache.fillIfAbsent(authorId, token, fromDb.stream()
                .limit(AuthorPostsCachePort.CAPACITY)
                .map(post -> new AuthorPostsCachePort.Entry(post.id(), post.createdAt().toEpochMilli()))
                .toList());
        return fromDb.stream()
                .limit(limit)
                .map(post -> new PostRef(post.id(), post.createdAt().toEpochMilli()))
                .toList();
    }
}

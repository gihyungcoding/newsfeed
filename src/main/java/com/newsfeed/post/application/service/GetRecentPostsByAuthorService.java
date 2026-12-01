package com.newsfeed.post.application.service;

import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase;
import com.newsfeed.post.application.port.in.GetRecentPostsByAuthorUseCase;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort;
import com.newsfeed.post.application.port.out.PostCachePort;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class GetRecentPostsByAuthorService implements GetRecentPostsByAuthorUseCase {

    private final AuthorPostsCachePort authorPostsCache;
    private final PostCachePort postCache;
    private final PostRepositoryPort postRepository;
    private final GetPostsByIdsUseCase getPostsByIdsUseCase;

    public GetRecentPostsByAuthorService(AuthorPostsCachePort authorPostsCache,
                                         PostCachePort postCache,
                                         PostRepositoryPort postRepository,
                                         GetPostsByIdsUseCase getPostsByIdsUseCase) {
        this.authorPostsCache = authorPostsCache;
        this.postCache = postCache;
        this.postRepository = postRepository;
        this.getPostsByIdsUseCase = getPostsByIdsUseCase;
    }

    @Override
    public List<GetPostsByIdsUseCase.PostView> recent(long authorId, int limit) {
        if (limit <= AuthorPostsCachePort.CAPACITY) {
            List<Long> cachedIds = authorPostsCache.recentPostIds(authorId, limit);
            if (!cachedIds.isEmpty()) {
                return getPostsByIdsUseCase.list(cachedIds);
            }
        }
        // 콜드 스타트(또는 캐시 용량을 넘는 요청): DB에서 읽는다.
        // 캐시는 요청 크기가 아니라 캐시 용량만큼 채운다 — 작은 요청으로 채운 캐시를 이후의 큰 요청이
        // 완전한 목록으로 믿으면 나머지 포스트가 사라진다.
        List<Post> fromDb = postRepository.findByAuthor(authorId, null, Math.max(limit, AuthorPostsCachePort.CAPACITY));
        authorPostsCache.fillIfAbsent(authorId, fromDb.stream()
                .limit(AuthorPostsCachePort.CAPACITY)
                .map(post -> new AuthorPostsCachePort.Entry(post.id(), post.createdAt().toEpochMilli()))
                .toList());

        // 실제로 반환할 포스트만 콘텐츠 캐시에 미리 채워, 이어지는 list() 호출이 DB를 다시 읽지 않게 한다.
        // 콘텐츠·횟수 조립은 getPostsByIdsUseCase에 위임해 조립 로직을 한 곳에 둔다.
        List<Post> page = fromDb.stream().limit(limit).toList();
        page.forEach(postCache::save);
        return getPostsByIdsUseCase.list(page.stream().map(Post::id).toList());
    }
}

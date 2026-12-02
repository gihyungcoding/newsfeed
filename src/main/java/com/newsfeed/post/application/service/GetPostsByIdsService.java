package com.newsfeed.post.application.service;

import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase;
import com.newsfeed.post.application.port.out.PostCachePort;
import com.newsfeed.post.application.port.out.PostCountCachePort;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import com.newsfeed.post.domain.PostCounts;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class GetPostsByIdsService implements GetPostsByIdsUseCase {

    private final PostCachePort postCache;
    private final PostRepositoryPort postRepository;
    private final PostCountCachePort postCountCache;

    public GetPostsByIdsService(PostCachePort postCache, PostRepositoryPort postRepository,
                                PostCountCachePort postCountCache) {
        this.postCache = postCache;
        this.postRepository = postRepository;
        this.postCountCache = postCountCache;
    }

    @Override
    public List<PostView> list(List<Long> postIds) {
        if (postIds.isEmpty()) {
            return List.of();
        }
        Map<Long, Post> posts = resolvePosts(postIds);
        // 실제로 존재하는 포스트만 횟수를 조회한다 — 존재하지 않는 postId(예: 없는 포스트에 대한
        // 좋아요 404 요청)까지 조회하면 cnt:post:{id}에 {0,0} 쓰레기 키가 계속 쌓인다
        Map<Long, PostCounts> counts = resolveCounts(postIds.stream().filter(posts::containsKey).toList());

        return postIds.stream()
                .filter(posts::containsKey)
                .map(id -> PostView.of(posts.get(id), counts.get(id)))
                .toList();
    }

    private Map<Long, Post> resolvePosts(List<Long> postIds) {
        // 캐시 조회는 파이프라인 1왕복, miss만 모아 IN 쿼리 1번, 채우기도 파이프라인 1왕복
        PostCachePort.Lookup cached = postCache.findAll(postIds);
        Map<Long, Post> resolved = new HashMap<>(cached.found());
        // 삭제 표시가 있는 글은 DB를 볼 필요 없이 "없는 글"이다 — 피드에 남은 삭제 글마다 DB를 치지 않는다
        List<Long> missIds = postIds.stream()
                .filter(id -> !resolved.containsKey(id) && !cached.deleted().contains(id))
                .toList();
        if (!missIds.isEmpty()) {
            List<Post> loaded = postRepository.findAllByIds(missIds);
            loaded.forEach(post -> resolved.put(post.id(), post));
            postCache.saveAll(loaded);
        }
        return resolved;
    }

    private Map<Long, PostCounts> resolveCounts(List<Long> postIds) {
        if (postIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, PostCounts> resolved = new HashMap<>(postCountCache.findAll(postIds));
        List<Long> missIds = postIds.stream().filter(id -> !resolved.containsKey(id)).toList();
        if (!missIds.isEmpty()) {
            Map<Long, PostCounts> loaded = new HashMap<>(postRepository.findCountsByIds(missIds));
            // postIds는 존재가 확인된 포스트뿐이라, 조회 사이에 삭제된 경우만 여기서 0으로 채워진다
            missIds.forEach(id -> loaded.putIfAbsent(id, PostCounts.zero()));
            resolved.putAll(loaded);
            postCountCache.saveAll(loaded);
        }
        return resolved;
    }
}

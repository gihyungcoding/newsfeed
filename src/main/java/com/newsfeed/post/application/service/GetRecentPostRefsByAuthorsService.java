package com.newsfeed.post.application.service;

import com.newsfeed.post.application.port.in.GetRecentPostRefsByAuthorsUseCase;
import com.newsfeed.post.application.port.in.PostRef;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class GetRecentPostRefsByAuthorsService implements GetRecentPostRefsByAuthorsUseCase {

    private final PostRepositoryPort postRepository;

    public GetRecentPostRefsByAuthorsService(PostRepositoryPort postRepository) {
        this.postRepository = postRepository;
    }

    @Override
    public List<PostRef> recentByAuthors(List<Long> authorIds, int limit) {
        if (authorIds.isEmpty()) {
            return List.of();
        }
        return postRepository.findRecentByAuthors(authorIds, limit).stream()
                .map(post -> new PostRef(post.id(), post.createdAt().toEpochMilli()))
                .toList();
    }
}

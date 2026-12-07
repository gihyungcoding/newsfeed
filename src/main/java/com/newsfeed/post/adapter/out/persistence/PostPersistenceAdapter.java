package com.newsfeed.post.adapter.out.persistence;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import com.newsfeed.post.domain.PostCounts;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Component
class PostPersistenceAdapter implements PostRepositoryPort {

    private final PostJpaRepository postJpaRepository;

    PostPersistenceAdapter(PostJpaRepository postJpaRepository) {
        this.postJpaRepository = postJpaRepository;
    }

    @Override
    public Post save(Post post) {
        return postJpaRepository.save(PostJpaEntity.from(post)).toDomain();
    }

    @Override
    public Optional<Post> findById(long postId) {
        return postJpaRepository.findById(postId).map(PostJpaEntity::toDomain);
    }

    @Override
    public List<Post> findByAuthor(long authorId, Cursor cursor, int size) {
        return postJpaRepository.findByAuthor(authorId,
                        cursor == null ? null : cursor.createdAt(),
                        cursor == null ? null : cursor.id(),
                        PageRequest.of(0, size))
                .stream().map(PostJpaEntity::toDomain).toList();
    }

    @Override
    public List<Post> findRecentByAuthors(List<Long> authorIds, int limit) {
        return postJpaRepository.findRecentByAuthors(authorIds, PageRequest.of(0, limit))
                .stream().map(PostJpaEntity::toDomain).toList();
    }

    @Override
    public List<Post> findRecentByAuthors(List<Long> authorIds, Cursor cursor, int limit) {
        if (cursor == null) {
            return findRecentByAuthors(authorIds, limit);
        }
        return postJpaRepository.findRecentByAuthorsBefore(authorIds, cursor.createdAt(), cursor.id(), PageRequest.of(0, limit))
                .stream().map(PostJpaEntity::toDomain).toList();
    }

    @Override
    public List<Post> findAllByIds(List<Long> postIds) {
        return postJpaRepository.findLiveByIds(postIds).stream().map(PostJpaEntity::toDomain).toList();
    }

    @Override
    public Optional<Long> findAuthorId(long postId) {
        return postJpaRepository.findAuthorId(postId);
    }

    @Override
    public boolean markDeleted(long postId, Instant at) {
        return postJpaRepository.markDeleted(postId, at) == 1;
    }

    @Override
    public Map<Long, PostCounts> findCountsByIds(List<Long> postIds) {
        return postJpaRepository.findAllById(postIds).stream()
                .collect(Collectors.toMap(PostJpaEntity::getId,
                        e -> new PostCounts(e.getLikeCount(), e.getReplyCount())));
    }

    @Override
    public boolean lockLive(long postId) {
        return postJpaRepository.lockLive(postId).isPresent();
    }

    @Override
    public void incrementLikeCount(long postId, int delta) {
        postJpaRepository.incrementLikeCount(postId, delta);
    }

    @Override
    public void incrementReplyCount(long postId, int delta) {
        postJpaRepository.incrementReplyCount(postId, delta);
    }
}

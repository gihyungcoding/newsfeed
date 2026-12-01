package com.newsfeed.engagement.adapter.out.persistence;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.application.port.out.ReplyRepositoryPort;
import com.newsfeed.engagement.domain.Reply;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
class ReplyPersistenceAdapter implements ReplyRepositoryPort {

    private final ReplyJpaRepository replyJpaRepository;

    ReplyPersistenceAdapter(ReplyJpaRepository replyJpaRepository) {
        this.replyJpaRepository = replyJpaRepository;
    }

    @Override
    public Reply save(Reply reply) {
        return replyJpaRepository.save(ReplyJpaEntity.from(reply)).toDomain();
    }

    @Override
    public List<Reply> findByPost(long postId, Cursor cursor, int size) {
        return replyJpaRepository.findByPost(postId,
                        cursor == null ? null : cursor.createdAt(),
                        cursor == null ? null : cursor.id(),
                        PageRequest.of(0, size))
                .stream().map(ReplyJpaEntity::toDomain).toList();
    }

    @Override
    public List<Reply> findAllByIds(List<Long> replyIds) {
        return replyJpaRepository.findAllById(replyIds).stream().map(ReplyJpaEntity::toDomain).toList();
    }
}

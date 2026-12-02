package com.newsfeed.engagement.application.service;

import com.newsfeed.common.error.ApiException;
import com.newsfeed.common.idempotency.IdempotencyKeys;
import com.newsfeed.common.idempotency.IdempotentRequest;
import com.newsfeed.engagement.application.port.in.CreateReplyUseCase;
import com.newsfeed.engagement.application.port.out.EngagementEventPublisherPort;
import com.newsfeed.engagement.application.port.out.ReplyRepositoryPort;
import com.newsfeed.engagement.domain.Reply;
import com.newsfeed.engagement.domain.event.ReplyCreatedEvent;
import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase;
import com.newsfeed.post.application.port.in.UpdatePostCountsUseCase;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CreateReplyService implements CreateReplyUseCase {

    private static final String OPERATION = "create-reply";

    private final ReplyRepositoryPort replyRepository;
    private final GetPostsByIdsUseCase getPostsByIdsUseCase;
    private final UpdatePostCountsUseCase updatePostCountsUseCase;
    private final EngagementEventPublisherPort eventPublisher;
    private final IdempotencyKeys idempotencyKeys;

    public CreateReplyService(ReplyRepositoryPort replyRepository,
                              GetPostsByIdsUseCase getPostsByIdsUseCase,
                              UpdatePostCountsUseCase updatePostCountsUseCase,
                              EngagementEventPublisherPort eventPublisher,
                              IdempotencyKeys idempotencyKeys) {
        this.idempotencyKeys = idempotencyKeys;
        this.replyRepository = replyRepository;
        this.getPostsByIdsUseCase = getPostsByIdsUseCase;
        this.updatePostCountsUseCase = updatePostCountsUseCase;
        this.eventPublisher = eventPublisher;
    }

    @Override
    @Transactional
    public Reply create(Command command) {
        if (command.idempotencyKey() == null) {
            return doCreate(command);
        }
        // 재시도면 답글도, 답글 수 증가도, 이벤트도 다시 일어나지 않는다
        return idempotencyKeys.execute(
                IdempotentRequest.of(command.authorId(), command.idempotencyKey(), OPERATION,
                        command.postId(), command.content()),
                () -> doCreate(command),
                Reply::id,
                replyId -> replyRepository.findAllByIds(List.of(replyId)).getFirst());
    }

    private Reply doCreate(Command command) {
        if (getPostsByIdsUseCase.list(List.of(command.postId())).isEmpty()) {
            throw ApiException.notFound("POST_NOT_FOUND", "포스트를 찾을 수 없습니다: " + command.postId());
        }
        Reply saved = replyRepository.save(Reply.create(command.postId(), command.authorId(), command.content()));
        updatePostCountsUseCase.incrementReplyCount(command.postId(), 1);
        eventPublisher.publish(new ReplyCreatedEvent(saved.id(), saved.postId(), saved.authorId(), saved.createdAt()));
        return saved;
    }
}

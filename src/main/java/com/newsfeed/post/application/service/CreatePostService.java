package com.newsfeed.post.application.service;

import com.newsfeed.common.idempotency.IdempotencyKeys;
import com.newsfeed.common.idempotency.IdempotentRequest;
import com.newsfeed.post.application.port.in.CreatePostUseCase;
import com.newsfeed.post.application.port.out.PostEventPublisherPort;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import com.newsfeed.post.domain.event.PostCreatedEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 포스트 발행 유스케이스. 한 트랜잭션에 묶이는 것: 멱등키 기록, 포스트 저장, post-created의 outbox 기록
 * (BEFORE_COMMIT 구독자). 캐시 적재는 커밋 후(AFTER_COMMIT) 구독자가 한다 — 롤백된 발행이 캐시로
 * 새어 나가지 않게 하기 위함이다.
 */
@Service
public class CreatePostService implements CreatePostUseCase {

    private static final String OPERATION = "create-post";

    private final PostRepositoryPort postRepository;
    private final PostEventPublisherPort eventPublisher;
    private final IdempotencyKeys idempotencyKeys;

    public CreatePostService(PostRepositoryPort postRepository, PostEventPublisherPort eventPublisher,
                             IdempotencyKeys idempotencyKeys) {
        this.postRepository = postRepository;
        this.eventPublisher = eventPublisher;
        this.idempotencyKeys = idempotencyKeys;
    }

    @Override
    @Transactional
    public Post create(Command command) {
        if (command.idempotencyKey() == null) {
            return doCreate(command);
        }
        // 재시도면 새로 만들지 않고 처음 만든 글을 돌려준다 — 이벤트도 다시 기록되지 않는다
        return idempotencyKeys.execute(
                IdempotentRequest.of(command.authorId(), command.idempotencyKey(), OPERATION, command.content()),
                () -> doCreate(command),
                Post::id,
                postId -> postRepository.findById(postId).orElseThrow());
    }

    private Post doCreate(Command command) {
        Post saved = postRepository.save(Post.create(command.authorId(), command.content()));
        eventPublisher.publish(new PostCreatedEvent(saved.id(), saved.authorId(), saved.content(), saved.createdAt()));
        return saved;
    }
}

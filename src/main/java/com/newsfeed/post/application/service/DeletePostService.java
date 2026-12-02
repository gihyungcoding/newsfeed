package com.newsfeed.post.application.service;

import com.newsfeed.common.error.ApiException;
import com.newsfeed.post.application.port.in.DeletePostUseCase;
import com.newsfeed.post.application.port.out.PostEventPublisherPort;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.event.PostDeletedEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * 글 삭제. DB에는 삭제 표시만 하고, 이미 퍼진 사본은 이렇게 처리한다 (docs/case-studies/09):
 * <ul>
 *   <li>본문 캐시: 삭제 표시(tombstone)를 남긴다 — 지우면 삭제 직전에 읽던 요청이 되살릴 수 있다</li>
 *   <li>작성자별 캐시(celebrity pull 원천): 뺀다</li>
 *   <li>팔로워 피드 캐시: 건드리지 않는다. 피드는 확정된 글만 본문을 조회하고 본문이 없는 글은 버리므로
 *       (late hydration), 남아 있는 postId는 읽을 때 걸러진다. 팔로워 수만큼의 역팬아웃을 하지 않는다.</li>
 * </ul>
 */
@Service
public class DeletePostService implements DeletePostUseCase {

    private final PostRepositoryPort postRepository;
    private final PostEventPublisherPort eventPublisher;

    public DeletePostService(PostRepositoryPort postRepository, PostEventPublisherPort eventPublisher) {
        this.postRepository = postRepository;
        this.eventPublisher = eventPublisher;
    }

    @Override
    @Transactional
    public void delete(long postId, long requesterId) {
        long authorId = postRepository.findAuthorId(postId)
                .orElseThrow(() -> ApiException.notFound("POST_NOT_FOUND", "포스트를 찾을 수 없습니다: " + postId));
        if (authorId != requesterId) {
            throw ApiException.forbidden("NOT_POST_AUTHOR", "작성자만 삭제할 수 있습니다");
        }
        // 이미 삭제됐으면 0행 — 이벤트를 다시 내지 않고 같은 결과(204)로 끝낸다
        if (postRepository.markDeleted(postId, Instant.now())) {
            eventPublisher.publish(new PostDeletedEvent(postId, authorId));
        }
    }
}

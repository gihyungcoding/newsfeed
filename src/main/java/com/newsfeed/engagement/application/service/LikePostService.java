package com.newsfeed.engagement.application.service;

import com.newsfeed.common.error.ApiException;
import com.newsfeed.engagement.application.port.in.LikePostUseCase;
import com.newsfeed.engagement.application.port.out.EngagementEventPublisherPort;
import com.newsfeed.engagement.application.port.out.LikeRepositoryPort;
import com.newsfeed.engagement.domain.event.PostLikedEvent;
import com.newsfeed.engagement.domain.event.PostUnlikedEvent;
import com.newsfeed.post.application.port.in.UpdatePostCountsUseCase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;


/**
 * 좋아요/취소. FollowService(user 컨텍스트)와 같은 구조 — DB 쓰기(관계 + 횟수 증감)는
 * 한 트랜잭션으로 묶고, Redis 캐시 동기화는 도메인 이벤트를 통해 커밋 후 처리한다.
 *
 * <p>횟수 증감은 이 트랜잭션 안에서 post 컨텍스트의 {@code UpdatePostCountsUseCase}를 호출해
 * 처리한다 — engagement는 posts 테이블이나 cnt:post 캐시를 직접 건드리지 않는다.
 */
@Service
public class LikePostService implements LikePostUseCase {

    private final LikeRepositoryPort likeRepository;
    private final UpdatePostCountsUseCase updatePostCountsUseCase;
    private final EngagementEventPublisherPort eventPublisher;

    public LikePostService(LikeRepositoryPort likeRepository,
                           UpdatePostCountsUseCase updatePostCountsUseCase,
                           EngagementEventPublisherPort eventPublisher) {
        this.likeRepository = likeRepository;
        this.updatePostCountsUseCase = updatePostCountsUseCase;
        this.eventPublisher = eventPublisher;
    }

    @Override
    @Transactional
    public void like(long postId, long userId) {
        // 글 행을 먼저 잠근다 — 같은 글의 좋아요는 여기서 줄을 선다 (UpdatePostCountsUseCase.lockLivePost)
        if (!updatePostCountsUseCase.lockLivePost(postId)) {
            throw ApiException.notFound("POST_NOT_FOUND", "포스트를 찾을 수 없습니다: " + postId);
        }
        if (likeRepository.exists(postId, userId)) {
            return; // 이미 좋아요 상태 — 멱등
        }
        try {
            likeRepository.insert(postId, userId);
        } catch (DataIntegrityViolationException e) {
            // 같은 글은 위의 잠금으로 줄을 서므로 여기 올 일이 없다 — 복합 PK가 최종 방어, 멱등하게 흡수
            return;
        }
        updatePostCountsUseCase.incrementLikeCount(postId, 1);
        eventPublisher.publish(new PostLikedEvent(postId, userId));
    }

    @Override
    @Transactional
    public void unlike(long postId, long userId) {
        // 글 행을 먼저 잠그지 않아도 된다 — FollowService.unfollow와 같은 이유 (docs/case-studies/15)
        if (!likeRepository.delete(postId, userId)) {
            return; // 좋아요 상태가 아니었음 — 멱등
        }
        updatePostCountsUseCase.incrementLikeCount(postId, -1);
        eventPublisher.publish(new PostUnlikedEvent(postId, userId));
    }

}

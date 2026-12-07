package com.newsfeed.user.application.service;

import com.newsfeed.common.error.ApiException;
import com.newsfeed.user.application.port.in.FollowUseCase;
import com.newsfeed.user.application.port.out.FollowRepositoryPort;
import com.newsfeed.user.application.port.out.UserEventPublisherPort;
import com.newsfeed.user.application.port.out.UserRepositoryPort;
import com.newsfeed.user.domain.event.UserFollowedEvent;
import com.newsfeed.user.domain.event.UserUnfollowedEvent;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 팔로우/언팔로우 유스케이스.
 *
 * <p>트랜잭션 안에서는 DB(원천)만 다루고, Redis 캐시 갱신은 도메인 이벤트를 발행해
 * 커밋 후(AFTER_COMMIT)에 수행한다 — 롤백된 트랜잭션이 캐시를 오염시키지 않게 하기 위함이다.
 * (docs/03-detailed-design.md §3.5)
 *
 * <p><b>잠금 순서.</b> 팔로우는 트랜잭션 맨 앞에서 두 users 행을 id 순으로 배타 잠금한다.
 * follows INSERT는 외래 키 검사로 두 users 행에 공유 잠금을 거는데, 횟수 UPDATE가 같은 행에
 * 배타 잠금을 요구한다. 같은 쌍의 두 트랜잭션이 공유 잠금을 함께 쥔 채 서로의 업그레이드를 기다리면
 * 데드락이다 — 횟수 UPDATE의 순서만 맞춰서는 막지 못한다. 먼저 배타 잠금을 쥐면 같은 쌍의 요청은
 * 줄을 서고, 외래 키 검사는 이미 쥔 잠금 위에서 지나간다. (docs/case-studies/15)
 */
@Service
public class FollowService implements FollowUseCase {

    private final UserRepositoryPort userRepository;
    private final FollowRepositoryPort followRepository;
    private final UserEventPublisherPort eventPublisher;

    public FollowService(UserRepositoryPort userRepository,
                         FollowRepositoryPort followRepository,
                         UserEventPublisherPort eventPublisher) {
        this.userRepository = userRepository;
        this.followRepository = followRepository;
        this.eventPublisher = eventPublisher;
    }

    @Override
    @Transactional
    public void follow(long followerId, long targetId) {
        if (followerId == targetId) {
            throw ApiException.badRequest("CANNOT_FOLLOW_SELF", "자기 자신을 팔로우할 수 없습니다");
        }
        lockBoth(followerId, targetId);
        if (followRepository.exists(followerId, targetId)) {
            throw ApiException.conflict("ALREADY_FOLLOWING", "이미 팔로우 중입니다");
        }

        try {
            followRepository.insert(followerId, targetId);
        } catch (DataIntegrityViolationException e) {
            // 같은 쌍은 위의 잠금으로 줄을 서므로 여기 올 일이 없다 — 복합 PK가 최종 방어한다
            throw ApiException.conflict("ALREADY_FOLLOWING", "이미 팔로우 중입니다");
        }
        applyCountDeltas(followerId, targetId, 1);

        eventPublisher.publish(new UserFollowedEvent(followerId, targetId));
    }

    @Override
    @Transactional
    public void unfollow(long followerId, long targetId) {
        // users를 먼저 잠그지 않아도 된다. 지우는 행 하나와 id 순의 횟수 UPDATE만 잠그므로,
        // users를 쥔 팔로우가 이 행을 기다리는 경우가 없다 — 팔로우의 exists는 잠그지 않는 읽기라
        // 아직 커밋되지 않은 삭제 앞에서는 행이 있다고 보고 409로 끝난다. (docs/case-studies/15)
        // 멱등: 팔로우 상태가 아니면 아무 일도 일어나지 않는다
        if (!followRepository.delete(followerId, targetId)) {
            return;
        }
        applyCountDeltas(followerId, targetId, -1);

        eventPublisher.publish(new UserUnfollowedEvent(followerId, targetId));
    }

    /** 두 행은 이미 lockInIdOrder로 잠겨 있다. 순서는 그 잠금과 맞춰 둔다. */
    private void applyCountDeltas(long followerId, long targetId, int delta) {
        if (followerId < targetId) {
            userRepository.incrementFollowingCount(followerId, delta);
            userRepository.incrementFollowerCount(targetId, delta);
        } else {
            userRepository.incrementFollowerCount(targetId, delta);
            userRepository.incrementFollowingCount(followerId, delta);
        }
    }

    /** 두 사용자를 잠그면서 존재도 확인한다. */
    private void lockBoth(long followerId, long targetId) {
        List<Long> locked = userRepository.lockInIdOrder(followerId, targetId);
        for (long userId : new long[]{followerId, targetId}) {
            if (!locked.contains(userId)) {
                throw ApiException.notFound("USER_NOT_FOUND", "사용자를 찾을 수 없습니다: " + userId);
            }
        }
    }
}

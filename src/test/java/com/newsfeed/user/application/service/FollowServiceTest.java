package com.newsfeed.user.application.service;

import com.newsfeed.common.error.ApiException;
import com.newsfeed.user.application.port.out.FollowRepositoryPort;
import com.newsfeed.user.application.port.out.UserEventPublisherPort;
import com.newsfeed.user.application.port.out.UserRepositoryPort;
import com.newsfeed.user.domain.event.UserFollowedEvent;
import com.newsfeed.user.domain.event.UserUnfollowedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 애플리케이션 계층 단위 테스트 — Spring 컨테이너 없이 포트를 모킹해서 검증한다.
 * 클린 아키텍처의 이점: 비즈니스 규칙을 DB/Redis 없이 빠르게 테스트할 수 있다.
 */
@ExtendWith(MockitoExtension.class)
class FollowServiceTest {

    @Mock
    UserRepositoryPort userRepository;

    @Mock
    FollowRepositoryPort followRepository;

    @Mock
    UserEventPublisherPort eventPublisher;

    @InjectMocks
    FollowService followService;

    @Test
    void 팔로우하면_관계_저장과_횟수_증가와_이벤트_발행이_일어난다() {
        given(userRepository.lockInIdOrder(1L, 2L)).willReturn(List.of(1L, 2L));
        given(followRepository.exists(1L, 2L)).willReturn(false);

        followService.follow(1L, 2L);

        verify(followRepository).insert(1L, 2L);
        verify(userRepository).incrementFollowerCount(2L, 1);   // 대상의 팔로워 +1
        verify(userRepository).incrementFollowingCount(1L, 1);  // 나의 팔로잉 +1
        verify(eventPublisher).publish(new UserFollowedEvent(1L, 2L));
    }

    @Test
    void 자기_자신은_팔로우할_수_없다() {
        assertThatThrownBy(() -> followService.follow(1L, 1L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("CANNOT_FOLLOW_SELF"));
    }

    @Test
    void 이미_팔로우_중이면_충돌_오류가_난다() {
        given(userRepository.lockInIdOrder(1L, 2L)).willReturn(List.of(1L, 2L));
        given(followRepository.exists(1L, 2L)).willReturn(true);

        assertThatThrownBy(() -> followService.follow(1L, 2L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("ALREADY_FOLLOWING"));

        verify(followRepository, never()).insert(1L, 2L);
    }

    @Test
    void 동시_중복_팔로우_경합은_409로_변환된다() {
        given(userRepository.lockInIdOrder(1L, 2L)).willReturn(List.of(1L, 2L));
        given(followRepository.exists(1L, 2L)).willReturn(false);
        // exists 통과 후 INSERT 시점에 다른 트랜잭션이 먼저 커밋한 상황
        willThrow(new DataIntegrityViolationException("duplicate key"))
                .given(followRepository).insert(1L, 2L);

        assertThatThrownBy(() -> followService.follow(1L, 2L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("ALREADY_FOLLOWING"));

        verify(userRepository, never()).incrementFollowerCount(anyLong(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void 횟수_갱신은_항상_id_오름차순으로_잠금을_획득한다() {
        given(userRepository.lockInIdOrder(1L, 2L)).willReturn(List.of(1L, 2L));
        given(userRepository.lockInIdOrder(5L, 3L)).willReturn(List.of(3L, 5L));
        given(followRepository.exists(anyLong(), anyLong())).willReturn(false);

        // follower(1) < target(2): following(1) 먼저
        followService.follow(1L, 2L);
        InOrder ascending = inOrder(userRepository, followRepository);
        ascending.verify(userRepository).lockInIdOrder(1L, 2L);   // 잠금이 어떤 쓰기보다 먼저
        ascending.verify(followRepository).insert(1L, 2L);
        ascending.verify(userRepository).incrementFollowingCount(1L, 1);
        ascending.verify(userRepository).incrementFollowerCount(2L, 1);

        // follower(5) > target(3): follower(3) 먼저 — 순서가 뒤집혀도 잠금은 오름차순
        followService.follow(5L, 3L);
        InOrder ascending2 = inOrder(userRepository);
        ascending2.verify(userRepository).incrementFollowerCount(3L, 1);
        ascending2.verify(userRepository).incrementFollowingCount(5L, 1);
    }

    @Test
    void 존재하지_않는_사용자를_팔로우하면_404다() {
        given(userRepository.lockInIdOrder(1L, 99L)).willReturn(List.of(1L));

        assertThatThrownBy(() -> followService.follow(1L, 99L))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("USER_NOT_FOUND"));

        verify(followRepository, never()).insert(1L, 99L);
    }

    @Test
    void 언팔로우하면_횟수가_감소하고_이벤트가_발행된다() {
        given(followRepository.delete(1L, 2L)).willReturn(true);

        followService.unfollow(1L, 2L);

        verify(userRepository).incrementFollowerCount(2L, -1);
        verify(userRepository).incrementFollowingCount(1L, -1);
        verify(eventPublisher).publish(new UserUnfollowedEvent(1L, 2L));
    }

    @Test
    void 팔로우_상태가_아니면_언팔로우는_아무_일도_하지_않는다() {
        given(followRepository.delete(1L, 2L)).willReturn(false);

        followService.unfollow(1L, 2L);

        verify(userRepository, never()).incrementFollowerCount(2L, -1);
        verify(eventPublisher, never()).publish(new UserUnfollowedEvent(1L, 2L));
    }
}

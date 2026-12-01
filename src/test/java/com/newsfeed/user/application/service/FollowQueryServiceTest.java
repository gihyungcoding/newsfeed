package com.newsfeed.user.application.service;

import com.newsfeed.user.application.port.out.CelebrityFolloweesCachePort;
import com.newsfeed.user.application.port.out.FollowRepositoryPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 피드 조회마다 불리는 celebrity 판정이 캐시 hit면 DB 조인을 타지 않는지 검증한다. */
@ExtendWith(MockitoExtension.class)
class FollowQueryServiceTest {

    @Mock
    FollowRepositoryPort followRepository;
    @Mock
    CelebrityFolloweesCachePort celebrityFolloweesCache;

    @InjectMocks
    FollowQueryService service;

    @Test
    void 캐시에_있으면_DB_조인을_실행하지_않는다() {
        given(celebrityFolloweesCache.find(1L, 1000)).willReturn(Optional.of(List.of(9L)));

        assertThat(service.celebrityFolloweeIds(1L, 1000)).containsExactly(9L);
        verify(followRepository, never()).findCelebrityFolloweeIds(anyLong(), anyInt());
    }

    @Test
    void celebrity를_팔로우하지_않는다는_빈_결과도_캐시_hit로_취급한다() {
        // 가장 흔한 답이 "없음"이다 — 이걸 캐싱하지 못하면 대부분의 요청이 DB로 간다
        given(celebrityFolloweesCache.find(1L, 1000)).willReturn(Optional.of(List.of()));

        assertThat(service.celebrityFolloweeIds(1L, 1000)).isEmpty();
        verify(followRepository, never()).findCelebrityFolloweeIds(anyLong(), anyInt());
    }

    @Test
    void 캐시가_없으면_DB에서_조회해_빈_결과까지_저장한다() {
        given(celebrityFolloweesCache.find(1L, 1000)).willReturn(Optional.empty());
        given(followRepository.findCelebrityFolloweeIds(1L, 1000)).willReturn(List.of());

        assertThat(service.celebrityFolloweeIds(1L, 1000)).isEmpty();
        verify(celebrityFolloweesCache).save(1L, 1000, List.of());
    }
}

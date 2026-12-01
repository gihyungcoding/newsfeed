package com.newsfeed.engagement.application.service;

import com.newsfeed.engagement.application.port.out.LikeRepositoryPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class GetLikedPostIdsServiceTest {

    @Mock
    LikeRepositoryPort likeRepository;

    @InjectMocks
    GetLikedPostIdsService service;

    @Test
    void 여러_포스트의_좋아요_여부를_쿼리_한_번으로_판정한다() {
        given(likeRepository.findLikedPostIds(1L, List.of(100L, 200L, 300L))).willReturn(Set.of(200L));

        assertThat(service.likedPostIds(List.of(100L, 200L, 300L), 1L)).containsExactly(200L);
        verify(likeRepository, times(1)).findLikedPostIds(anyLong(), anyCollection());
    }

    @Test
    void 빈_입력이면_조회하지_않는다() {
        assertThat(service.likedPostIds(List.of(), 1L)).isEmpty();
        verify(likeRepository, never()).findLikedPostIds(anyLong(), anyCollection());
    }
}

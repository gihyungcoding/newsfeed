package com.newsfeed.post.application.service;

import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase;
import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase.PostView;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort.Entry;
import com.newsfeed.post.application.port.out.PostCachePort;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** celebrity pull의 세 경로 — 캐시 hit / 콜드 스타트 재구성 / 캐시 용량을 넘는 요청. */
@ExtendWith(MockitoExtension.class)
class GetRecentPostsByAuthorServiceTest {

    @Mock
    AuthorPostsCachePort authorPostsCache;
    @Mock
    PostCachePort postCache;
    @Mock
    PostRepositoryPort postRepository;
    @Mock
    GetPostsByIdsUseCase getPostsByIdsUseCase;

    @InjectMocks
    GetRecentPostsByAuthorService service;

    private PostView view(long id) {
        return new PostView(id, 9L, "content-" + id, 0, 0, Instant.ofEpochMilli(1000L * id));
    }

    private Post post(long id) {
        return new Post(id, 9L, "content-" + id, Instant.ofEpochMilli(1000L * id));
    }

    @Test
    void author_posts_캐시가_있으면_DB를_조회하지_않는다() {
        given(authorPostsCache.recentPostIds(9L, 20)).willReturn(List.of(2L, 1L));
        given(getPostsByIdsUseCase.list(List.of(2L, 1L))).willReturn(List.of(view(2L), view(1L)));

        List<PostView> result = service.recent(9L, 20);

        assertThat(result).extracting(PostView::id).containsExactly(2L, 1L);
        verify(postRepository, never()).findByAuthor(anyLong(), org.mockito.ArgumentMatchers.any(), anyInt());
    }

    @Test
    void 콜드_스타트면_요청_크기가_아니라_캐시_용량만큼_채우고_요청_크기만_반환한다() {
        given(authorPostsCache.recentPostIds(9L, 1)).willReturn(List.of());
        given(postRepository.findByAuthor(9L, null, AuthorPostsCachePort.CAPACITY)).willReturn(List.of(post(2L), post(1L)));
        given(getPostsByIdsUseCase.list(List.of(2L))).willReturn(List.of(view(2L)));

        List<PostView> result = service.recent(9L, 1);

        assertThat(result).extracting(PostView::id).containsExactly(2L);
        // 1건만 요청했어도 캐시는 DB에서 읽은 전부로 채운다 — 이후 큰 요청이 1건짜리 캐시를 믿지 않도록
        verify(authorPostsCache).fillIfAbsent(9L, List.of(new Entry(2L, 2000L), new Entry(1L, 1000L)));
        verify(postCache).save(post(2L));
        verify(postCache, never()).save(post(1L));
    }

    @Test
    void 캐시_용량보다_큰_요청은_캐시를_보지_않고_DB에서_읽는다() {
        int limit = AuthorPostsCachePort.CAPACITY + 50;
        given(postRepository.findByAuthor(9L, null, limit)).willReturn(List.of(post(1L)));
        given(getPostsByIdsUseCase.list(List.of(1L))).willReturn(List.of(view(1L)));

        service.recent(9L, limit);

        verify(authorPostsCache, never()).recentPostIds(anyLong(), anyInt());
    }
}

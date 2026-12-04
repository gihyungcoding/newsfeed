package com.newsfeed.post.application.service;

import com.newsfeed.post.application.port.in.PostRef;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort;
import com.newsfeed.post.application.port.out.AuthorPostsCachePort.Entry;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * celebrity pull의 세 경로 — 캐시 hit / 콜드 스타트 재구성 / 캐시 용량을 넘는 요청.
 * 본문은 읽지 않고 (id, 작성시각) 참조만 돌려준다 — 본문 조회는 피드가 최종 페이지를 정한 뒤에 한다.
 */
@ExtendWith(MockitoExtension.class)
class GetRecentPostsByAuthorServiceTest {

    @Mock
    AuthorPostsCachePort authorPostsCache;
    @Mock
    PostRepositoryPort postRepository;

    @InjectMocks
    GetRecentPostsByAuthorService service;

    private Post post(long id) {
        return new Post(id, 9L, "content-" + id, Instant.ofEpochMilli(1000L * id));
    }

    @Test
    void author_posts_캐시가_있으면_DB를_조회하지_않고_참조를_돌려준다() {
        given(authorPostsCache.recentEntries(9L, 20)).willReturn(List.of(new Entry(2L, 2000L), new Entry(1L, 1000L)));

        List<PostRef> result = service.recent(9L, 20);

        assertThat(result).containsExactly(new PostRef(2L, 2000L), new PostRef(1L, 1000L));
        verify(postRepository, never()).findByAuthor(anyLong(), any(), anyInt());
    }

    @Test
    void 콜드_스타트면_요청_크기가_아니라_캐시_용량만큼_채우고_요청_크기만_반환한다() {
        given(authorPostsCache.recentEntries(9L, 1)).willReturn(List.of());
        given(authorPostsCache.beginFill(9L)).willReturn("t");
        given(postRepository.findByAuthor(9L, null, AuthorPostsCachePort.CAPACITY)).willReturn(List.of(post(2L), post(1L)));

        List<PostRef> result = service.recent(9L, 1);

        assertThat(result).containsExactly(new PostRef(2L, 2000L));
        // 1건만 요청했어도 캐시는 DB에서 읽은 전부로 채운다 — 이후 큰 요청이 1건짜리 캐시를 믿지 않도록
        // 토큰은 DB를 읽기 전에 받는다 — 읽은 뒤 쓴 글의 건너뛴 추가를 알아차리기 위해 (케이스 12)
        var order = inOrder(authorPostsCache, postRepository);
        order.verify(authorPostsCache).beginFill(9L);
        order.verify(postRepository).findByAuthor(9L, null, AuthorPostsCachePort.CAPACITY);
        order.verify(authorPostsCache).fillIfAbsent(9L, "t", List.of(new Entry(2L, 2000L), new Entry(1L, 1000L)));
    }

    @Test
    void 캐시_용량보다_큰_요청은_캐시를_보지_않고_DB에서_읽는다() {
        int limit = AuthorPostsCachePort.CAPACITY + 50;
        given(postRepository.findByAuthor(9L, null, limit)).willReturn(List.of(post(1L)));

        assertThat(service.recent(9L, limit)).containsExactly(new PostRef(1L, 1000L));

        verify(authorPostsCache, never()).recentEntries(anyLong(), anyInt());
    }
}

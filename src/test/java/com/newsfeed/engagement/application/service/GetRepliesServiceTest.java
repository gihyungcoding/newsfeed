package com.newsfeed.engagement.application.service;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.application.port.in.GetRepliesUseCase.PagedReplies;
import com.newsfeed.engagement.application.port.out.PostRepliesCachePort;
import com.newsfeed.engagement.application.port.out.PostRepliesCachePort.Entry;
import com.newsfeed.engagement.application.port.out.ReplyRepositoryPort;
import com.newsfeed.engagement.domain.Reply;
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

/** 첫 페이지는 캐시 우선, 깊은 페이지네이션/콜드 스타트는 DB — 각 경로를 검증한다. */
@ExtendWith(MockitoExtension.class)
class GetRepliesServiceTest {

    @Mock
    PostRepliesCachePort postRepliesCache;
    @Mock
    ReplyRepositoryPort replyRepository;

    @InjectMocks
    GetRepliesService service;

    private Reply reply(long id, long createdAtMillis) {
        return new Reply(id, 100L, 2L, "reply-" + id, Instant.ofEpochMilli(createdAtMillis));
    }

    @Test
    void 첫_페이지에_캐시가_있으면_DB_목록_조회_없이_작성시각_역순으로_반환한다() {
        given(postRepliesCache.recentReplyIds(100L, 20)).willReturn(List.of(1L, 2L));
        // findAllById는 순서를 보장하지 않으므로 일부러 뒤섞인 순서로 돌려준다
        given(replyRepository.findAllByIds(List.of(1L, 2L))).willReturn(List.of(reply(1L, 1000), reply(2L, 2000)));

        PagedReplies result = service.list(100L, null, 20);

        assertThat(result.items()).extracting(Reply::id).containsExactly(2L, 1L);
        verify(replyRepository, never()).findByPost(anyLong(), any(), anyInt());
    }

    @Test
    void 콜드_스타트면_캐시_용량만큼_채우고_요청_크기만_반환한다() {
        given(postRepliesCache.recentReplyIds(100L, 1)).willReturn(List.of());
        given(postRepliesCache.beginFill(100L)).willReturn("t");
        given(replyRepository.findByPost(100L, null, PostRepliesCachePort.CAPACITY))
                .willReturn(List.of(reply(2L, 2000), reply(1L, 1000)));

        PagedReplies result = service.list(100L, null, 1);

        assertThat(result.items()).extracting(Reply::id).containsExactly(2L);
        assertThat(result.nextCursor()).isEqualTo(new Cursor(2000L, 2L));
        var order = inOrder(postRepliesCache, replyRepository);
        order.verify(postRepliesCache).beginFill(100L); // 반드시 DB를 읽기 전에
        order.verify(replyRepository).findByPost(100L, null, PostRepliesCachePort.CAPACITY);
        order.verify(postRepliesCache).fillIfAbsent(100L, "t", List.of(new Entry(2L, 2000L), new Entry(1L, 1000L)));
    }

    @Test
    void 커서가_있으면_캐시를_보지_않고_DB로_깊은_페이지를_조회한다() {
        Cursor cursor = new Cursor(5000L, 7L);
        given(replyRepository.findByPost(100L, cursor, 20)).willReturn(List.of(reply(1L, 1000)));

        PagedReplies result = service.list(100L, cursor, 20);

        assertThat(result.items()).extracting(Reply::id).containsExactly(1L);
        verify(postRepliesCache, never()).recentReplyIds(anyLong(), anyInt());
        verify(postRepliesCache, never()).fillIfAbsent(anyLong(), any(), any()); // 깊은 페이지는 캐시에 적재하지 않는다
    }

    @Test
    void 캐시_용량보다_큰_첫_페이지_요청은_DB에서_읽는다() {
        int size = PostRepliesCachePort.CAPACITY + 1;
        given(replyRepository.findByPost(100L, null, size)).willReturn(List.of(reply(1L, 1000)));

        service.list(100L, null, size);

        verify(postRepliesCache, never()).recentReplyIds(anyLong(), anyInt());
    }
}

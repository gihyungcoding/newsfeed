package com.newsfeed.engagement.application.service;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.application.port.in.GetRepliesUseCase;
import com.newsfeed.engagement.application.port.out.PostRepliesCachePort;
import com.newsfeed.engagement.application.port.out.ReplyRepositoryPort;
import com.newsfeed.engagement.domain.Reply;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;

/**
 * post 컨텍스트의 GetRecentPostsByAuthorService와 같은 하이브리드 구조 —
 * 첫 페이지(cursor 없음)는 캐시 우선, 그보다 깊은 페이지네이션이나 콜드 스타트는 DB로.
 */
@Service
public class GetRepliesService implements GetRepliesUseCase {

    /** 최신순 정렬. 같은 밀리초면 id가 큰 쪽이 먼저 — DB keyset 조건과 같은 순서여야 커서가 일관된다. */
    private static final Comparator<Reply> NEWEST_FIRST =
            Comparator.comparing(Reply::createdAt).thenComparing(Reply::id).reversed();

    private final PostRepliesCachePort postRepliesCache;
    private final ReplyRepositoryPort replyRepository;

    public GetRepliesService(PostRepliesCachePort postRepliesCache, ReplyRepositoryPort replyRepository) {
        this.postRepliesCache = postRepliesCache;
        this.replyRepository = replyRepository;
    }

    @Override
    public PagedReplies list(long postId, Cursor cursor, int size) {
        if (cursor == null && size <= PostRepliesCachePort.CAPACITY) {
            return firstPage(postId, size);
        }
        List<Reply> items = replyRepository.findByPost(postId, cursor, size);
        return new PagedReplies(items, nextCursor(items, size));
    }

    private PagedReplies firstPage(long postId, int size) {
        List<Long> cachedIds = postRepliesCache.recentReplyIds(postId, size);
        if (!cachedIds.isEmpty()) {
            List<Reply> replies = replyRepository.findAllByIds(cachedIds).stream().sorted(NEWEST_FIRST).toList();
            return new PagedReplies(replies, nextCursor(replies, size));
        }
        // 콜드 스타트: 캐시를 요청 크기가 아니라 캐시 용량만큼 채운 뒤, 그중 요청 크기만 반환한다
        String token = postRepliesCache.beginFill(postId); // 반드시 DB를 읽기 전에
        List<Reply> fromDb = replyRepository.findByPost(postId, null, PostRepliesCachePort.CAPACITY);
        postRepliesCache.fillIfAbsent(postId, token, fromDb.stream()
                .map(r -> new PostRepliesCachePort.Entry(r.id(), r.createdAt().toEpochMilli()))
                .toList());
        List<Reply> page = fromDb.stream().limit(size).toList();
        return new PagedReplies(page, nextCursor(page, size));
    }

    private Cursor nextCursor(List<Reply> items, int size) {
        if (items.size() != size) {
            return null;
        }
        Reply last = items.get(items.size() - 1);
        return Cursor.of(last.createdAt(), last.id());
    }
}

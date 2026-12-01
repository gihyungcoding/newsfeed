package com.newsfeed.engagement.application.service;

import com.newsfeed.engagement.application.port.in.GetRepliesUseCase;
import com.newsfeed.engagement.application.port.out.PostRepliesCachePort;
import com.newsfeed.engagement.application.port.out.ReplyRepositoryPort;
import com.newsfeed.engagement.domain.Reply;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

/**
 * post 컨텍스트의 GetRecentPostsByAuthorService와 같은 하이브리드 구조 —
 * 첫 페이지(cursor 없음)는 캐시 우선, 그보다 깊은 페이지네이션이나 콜드 스타트는 DB로.
 */
@Service
public class GetRepliesService implements GetRepliesUseCase {

    private final PostRepliesCachePort postRepliesCache;
    private final ReplyRepositoryPort replyRepository;

    public GetRepliesService(PostRepliesCachePort postRepliesCache, ReplyRepositoryPort replyRepository) {
        this.postRepliesCache = postRepliesCache;
        this.replyRepository = replyRepository;
    }

    @Override
    public PagedReplies list(long postId, Long cursorEpochMillis, int size) {
        if (cursorEpochMillis == null && size <= PostRepliesCachePort.CAPACITY) {
            return firstPage(postId, size);
        }
        Instant cursor = cursorEpochMillis == null ? null : Instant.ofEpochMilli(cursorEpochMillis);
        List<Reply> items = replyRepository.findByPost(postId, cursor, size);
        return new PagedReplies(items, nextCursor(items, size));
    }

    private PagedReplies firstPage(long postId, int size) {
        List<Long> cachedIds = postRepliesCache.recentReplyIds(postId, size);
        if (!cachedIds.isEmpty()) {
            List<Reply> replies = replyRepository.findAllByIds(cachedIds).stream()
                    .sorted(Comparator.comparing(Reply::createdAt).reversed())
                    .toList();
            return new PagedReplies(replies, nextCursor(replies, size));
        }
        // 콜드 스타트: 캐시를 요청 크기가 아니라 캐시 용량만큼 채운 뒤, 그중 요청 크기만 반환한다
        List<Reply> fromDb = replyRepository.findByPost(postId, null, PostRepliesCachePort.CAPACITY);
        postRepliesCache.fillIfAbsent(postId, fromDb.stream()
                .map(r -> new PostRepliesCachePort.Entry(r.id(), r.createdAt().toEpochMilli()))
                .toList());
        List<Reply> page = fromDb.stream().limit(size).toList();
        return new PagedReplies(page, nextCursor(page, size));
    }

    private Long nextCursor(List<Reply> items, int size) {
        return items.size() == size ? items.get(items.size() - 1).createdAt().toEpochMilli() : null;
    }
}

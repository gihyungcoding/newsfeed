package com.newsfeed.feed.application.service;

import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.application.port.in.GetLikedPostIdsUseCase;
import com.newsfeed.feed.CelebrityThresholdProperties;
import com.newsfeed.feed.FeedCacheProperties;
import com.newsfeed.feed.application.port.in.GetFeedUseCase;
import com.newsfeed.feed.application.port.out.FeedCachePort;
import com.newsfeed.feed.domain.PushedPost;
import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase;
import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase.PostView;
import com.newsfeed.post.application.port.in.GetRecentPostRefsByAuthorsUseCase;
import com.newsfeed.post.application.port.in.GetRecentPostsByAuthorUseCase;
import com.newsfeed.user.application.port.in.GetCelebrityFolloweesUseCase;
import com.newsfeed.user.application.port.in.GetFollowingIdsUseCase;
import com.newsfeed.user.application.port.in.GetUserSummaryUseCase;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 하이브리드 뉴스피드 조회 (docs/03-detailed-design.md §3.4).
 * push분(feed:{userId} 캐시)과 celebrity pull분을 postId 기준으로 합쳐 최신순으로 자른다.
 */
@Service
public class GetFeedService implements GetFeedUseCase {

    /** 최신순. 같은 밀리초면 postId가 큰 쪽이 먼저 — 커서({@link Cursor})와 Redis 정렬이 같은 규칙을 따른다. */
    private static final Comparator<PostView> NEWEST_FIRST =
            Comparator.comparing(PostView::createdAt).thenComparingLong(PostView::id).reversed();

    private final FeedCachePort feedCachePort;
    private final GetCelebrityFolloweesUseCase getCelebrityFolloweesUseCase;
    private final GetFollowingIdsUseCase getFollowingIdsUseCase;
    private final GetRecentPostsByAuthorUseCase getRecentPostsByAuthorUseCase;
    private final GetRecentPostRefsByAuthorsUseCase getRecentPostRefsByAuthorsUseCase;
    private final GetPostsByIdsUseCase getPostsByIdsUseCase;
    private final GetUserSummaryUseCase getUserSummaryUseCase;
    private final GetLikedPostIdsUseCase getLikedPostIdsUseCase;
    private final CelebrityThresholdProperties celebrityThresholdProperties;
    private final FeedCacheProperties feedCacheProperties;

    public GetFeedService(FeedCachePort feedCachePort,
                          GetCelebrityFolloweesUseCase getCelebrityFolloweesUseCase,
                          GetFollowingIdsUseCase getFollowingIdsUseCase,
                          GetRecentPostsByAuthorUseCase getRecentPostsByAuthorUseCase,
                          GetRecentPostRefsByAuthorsUseCase getRecentPostRefsByAuthorsUseCase,
                          GetPostsByIdsUseCase getPostsByIdsUseCase,
                          GetUserSummaryUseCase getUserSummaryUseCase,
                          GetLikedPostIdsUseCase getLikedPostIdsUseCase,
                          CelebrityThresholdProperties celebrityThresholdProperties,
                          FeedCacheProperties feedCacheProperties) {
        this.feedCachePort = feedCachePort;
        this.getCelebrityFolloweesUseCase = getCelebrityFolloweesUseCase;
        this.getFollowingIdsUseCase = getFollowingIdsUseCase;
        this.getRecentPostsByAuthorUseCase = getRecentPostsByAuthorUseCase;
        this.getRecentPostRefsByAuthorsUseCase = getRecentPostRefsByAuthorsUseCase;
        this.getPostsByIdsUseCase = getPostsByIdsUseCase;
        this.getUserSummaryUseCase = getUserSummaryUseCase;
        this.getLikedPostIdsUseCase = getLikedPostIdsUseCase;
        this.celebrityThresholdProperties = celebrityThresholdProperties;
        this.feedCacheProperties = feedCacheProperties;
    }

    @Override
    public FeedPage get(long userId, Cursor cursor, int size) {
        List<Long> celebrityIds = getCelebrityFolloweesUseCase.celebrityFolloweeIds(
                userId, celebrityThresholdProperties.celebrityThreshold());

        if (!feedCachePort.exists(userId)) {
            rebuildFeedCache(userId, celebrityIds);
        }
        List<PushedPost> pushed = feedCachePort.readPushed(userId, cursor, size);
        List<PostView> pushedViews = getPostsByIdsUseCase.list(pushed.stream().map(PushedPost::postId).toList());

        List<PostView> celebrityViews = celebrityIds.stream()
                .flatMap(id -> getRecentPostsByAuthorUseCase.recent(id, size).stream())
                // celebrity pull은 "최근 N개"만 가져오므로, 페이지네이션 커서보다 최신인(이미 이전
                // 페이지에서 봤을) 항목은 걸러낸다. 커서보다 오래된 celebrity 과거 이력까지 깊이
                // 페이지네이션하는 것은 이 캐시(최근 100개)의 범위 밖이라 지원하지 않는다 — 의도적으로
                // 범위에서 제외한 트레이드오프 (docs/03-detailed-design.md §3.4).
                .filter(view -> cursor == null || cursor.isFollowedBy(view.createdAt().toEpochMilli(), view.id()))
                .toList();

        // postId 기준 중복 제거: celebrity 판정 시점 차이로 push/pull 양쪽에 같은 포스트가
        // 걸칠 수 있다 (docs §3.1) — push분을 우선한다.
        Map<Long, PostView> merged = new HashMap<>();
        pushedViews.forEach(view -> merged.put(view.id(), view));
        celebrityViews.forEach(view -> merged.putIfAbsent(view.id(), view));

        List<PostView> ordered = merged.values().stream()
                .sorted(NEWEST_FIRST)
                .limit(size)
                .toList();

        // 이 페이지에 실릴 postId 전체를 한 번에 넘겨 좋아요 여부를 배치로 조회한다
        // (아이템별로 호출하면 N번의 캐시/DB 왕복이 생긴다)
        Set<Long> likedPostIds = getLikedPostIdsUseCase.likedPostIds(
                ordered.stream().map(PostView::id).toList(), userId);

        Map<Long, GetUserSummaryUseCase.UserSummary> authorCache = new HashMap<>();
        List<FeedItem> items = ordered.stream()
                .map(view -> toFeedItem(view, authorCache, likedPostIds))
                .toList();

        Cursor nextCursor = items.size() == size
                ? Cursor.of(items.get(items.size() - 1).createdAt(), items.get(items.size() - 1).postId())
                : null;

        return new FeedPage(items, nextCursor);
    }

    /**
     * 콜드 스타트: 피드 캐시가 없으면(신규 사용자, TTL 만료된 장기 미접속자, Redis 재시작) DB에서 재구성한다.
     * 팬아웃은 이미 존재하는 피드에만 push하므로, 캐시가 없는 동안 발행된 글도 여기서 함께 채워진다.
     * celebrity는 조회 시점에 따로 pull해서 병합하므로 재구성 대상에서 뺀다.
     *
     * <p>팔로잉이 없거나 그들의 글이 하나도 없으면 채울 것이 없어 키가 생기지 않고, 다음 조회도 재구성을
     * 시도한다. 이때 비용은 팔로잉 목록 조회(인덱스 범위 조회) 한 번이라 감수한다.
     */
    private void rebuildFeedCache(long userId, List<Long> celebrityIds) {
        Set<Long> celebrities = Set.copyOf(celebrityIds);
        List<Long> authorIds = getFollowingIdsUseCase.followingIds(userId).stream()
                .filter(id -> !celebrities.contains(id))
                .toList();
        if (authorIds.isEmpty()) {
            return;
        }
        List<PushedPost> entries = getRecentPostRefsByAuthorsUseCase
                .recentByAuthors(authorIds, feedCacheProperties.maxSize()).stream()
                .map(ref -> new PushedPost(ref.postId(), ref.createdAtEpochMillis()))
                .toList();
        feedCachePort.fillIfAbsent(userId, entries);
    }

    private FeedItem toFeedItem(PostView view, Map<Long, GetUserSummaryUseCase.UserSummary> authorCache,
                                Set<Long> likedPostIds) {
        // 같은 작성자의 포스트가 여러 개일 수 있어(특히 celebrity), 요청 하나 안에서는 캐싱해 중복 조회를 줄인다
        GetUserSummaryUseCase.UserSummary summary = authorCache.computeIfAbsent(
                view.authorId(), getUserSummaryUseCase::getSummary);
        AuthorInfo author = new AuthorInfo(summary.id(), summary.username(), summary.displayName());
        return new FeedItem(view.id(), view.content(), view.createdAt(), author,
                view.likeCount(), view.replyCount(), likedPostIds.contains(view.id()));
    }
}

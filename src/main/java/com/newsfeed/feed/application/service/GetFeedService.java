package com.newsfeed.feed.application.service;

import com.newsfeed.common.cache.CacheUnavailableException;
import com.newsfeed.common.error.ApiException;
import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.feed.FeedDegradeProperties;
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
import com.newsfeed.post.application.port.in.PostRef;
import com.newsfeed.user.application.port.in.GetCelebrityFolloweesUseCase;
import com.newsfeed.user.application.port.in.GetFollowingIdsUseCase;
import com.newsfeed.user.application.port.in.GetUserSummaryUseCase;
import org.springframework.stereotype.Service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.concurrent.Semaphore;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 하이브리드 뉴스피드 조회 (docs/03-detailed-design.md §3.4).
 * push분(feed:{userId} 캐시)과 celebrity pull분을 postId 기준으로 합쳐 최신순으로 자른다.
 *
 * <p>피드 캐시(Redis)를 쓸 수 없으면 팔로잉 전원의 글을 DB에서 직접 모아 같은 형식의 페이지를 만든다
 * (fanout-on-read로 일시 전환). 이 조회는 캐시 경로보다 훨씬 비싸서 동시 실행 수에 상한을 두고, 넘치면
 * DB까지 함께 쓰러지지 않도록 바로 503을 돌려준다 (docs/case-studies/07).
 */
@Service
public class GetFeedService implements GetFeedUseCase {

    /** 최신순. 같은 밀리초면 postId가 큰 쪽이 먼저 — 커서({@link Cursor})와 Redis 정렬이 같은 규칙을 따른다. */
    private static final Comparator<PostRef> NEWEST_FIRST =
            Comparator.comparingLong(PostRef::createdAtEpochMillis).thenComparingLong(PostRef::postId).reversed();

    private static final int MAX_REBUILD_ATTEMPTS = 3;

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
    private final Semaphore dbFallbackPermits;
    private final Counter servedFromDatabase;
    private final Counter rejected;

    public GetFeedService(FeedCachePort feedCachePort,
                          GetCelebrityFolloweesUseCase getCelebrityFolloweesUseCase,
                          GetFollowingIdsUseCase getFollowingIdsUseCase,
                          GetRecentPostsByAuthorUseCase getRecentPostsByAuthorUseCase,
                          GetRecentPostRefsByAuthorsUseCase getRecentPostRefsByAuthorsUseCase,
                          GetPostsByIdsUseCase getPostsByIdsUseCase,
                          GetUserSummaryUseCase getUserSummaryUseCase,
                          GetLikedPostIdsUseCase getLikedPostIdsUseCase,
                          CelebrityThresholdProperties celebrityThresholdProperties,
                          FeedCacheProperties feedCacheProperties,
                          FeedDegradeProperties feedDegradeProperties,
                          MeterRegistry meterRegistry) {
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
        this.dbFallbackPermits = new Semaphore(feedDegradeProperties.dbFallbackConcurrency());
        // 피드 캐시 장애 중의 동작 — db: DB에서 조립해 응답, rejected: 동시 실행 상한 초과로 503
        this.servedFromDatabase = Counter.builder("newsfeed.feed.degraded").tag("result", "db")
                .description("피드 캐시를 쓸 수 없어 대체 경로로 처리한 피드 조회").register(meterRegistry);
        this.rejected = Counter.builder("newsfeed.feed.degraded").tag("result", "rejected")
                .description("피드 캐시를 쓸 수 없어 대체 경로로 처리한 피드 조회").register(meterRegistry);
    }

    @Override
    public FeedPage get(long userId, Cursor cursor, int size) {
        List<PostRef> page;
        try {
            page = pageFromCache(userId, cursor, size);
        } catch (CacheUnavailableException e) {
            return pageFromDatabase(userId, cursor, size);
        }
        return assemble(userId, page, size);
    }

    /** 피드 캐시 없이 팔로잉 전원(celebrity 포함)의 글을 DB에서 바로 모은다. 결과 형식과 정렬 규칙은 같다. */
    private FeedPage pageFromDatabase(long userId, Cursor cursor, int size) {
        if (!dbFallbackPermits.tryAcquire()) {
            rejected.increment();
            throw ApiException.serviceUnavailable("FEED_TEMPORARILY_UNAVAILABLE",
                    "피드를 일시적으로 불러올 수 없습니다. 잠시 후 다시 시도해 주세요");
        }
        servedFromDatabase.increment();
        try {
            List<Long> authorIds = getFollowingIdsUseCase.followingIds(userId);
            return assemble(userId, getRecentPostRefsByAuthorsUseCase.recentByAuthors(authorIds, cursor, size), size);
        } finally {
            dbFallbackPermits.release();
        }
    }

    private List<PostRef> pageFromCache(long userId, Cursor cursor, int size) {
        // 피드 캐시를 먼저 확인한다 — 쓸 수 없으면 아래의 celebrity 판정(캐시 miss면 DB 조인)은 낭비다
        boolean feedCached = feedCachePort.exists(userId);
        List<Long> celebrityIds = getCelebrityFolloweesUseCase.celebrityFolloweeIds(
                userId, celebrityThresholdProperties.celebrityThreshold());

        if (!feedCached) {
            rebuildFeedCache(userId, celebrityIds);
        }

        // 1) 참조(postId, 작성시각)만으로 이 페이지에 실릴 글을 먼저 정한다. push분 size개와
        //    celebrity마다 size개를 모두 본문까지 읽으면, 버려질 글까지 조회하게 된다.
        List<PostRef> pushed = feedCachePort.readPushed(userId, cursor, size).stream()
                .map(p -> new PostRef(p.postId(), p.createdAtEpochMillis()))
                .toList();
        List<PostRef> celebrity = celebrityIds.stream()
                .flatMap(id -> getRecentPostsByAuthorUseCase.recent(id, size).stream())
                // celebrity pull은 "최근 N개"만 가져오므로, 페이지네이션 커서보다 최신인(이미 이전
                // 페이지에서 봤을) 항목은 걸러낸다. 커서보다 오래된 celebrity 과거 이력까지 깊이
                // 페이지네이션하는 것은 이 캐시(최근 100개)의 범위 밖이라 지원하지 않는다 — 의도적으로
                // 범위에서 제외한 트레이드오프 (docs/03-detailed-design.md §3.4).
                .filter(ref -> cursor == null || cursor.isFollowedBy(ref.createdAtEpochMillis(), ref.postId()))
                .toList();

        // postId 기준 중복 제거: celebrity 판정 시점 차이로 push/pull 양쪽에 같은 포스트가
        // 걸칠 수 있다 (docs §3.1) — push분을 우선한다.
        Map<Long, PostRef> merged = new HashMap<>();
        pushed.forEach(ref -> merged.put(ref.postId(), ref));
        celebrity.forEach(ref -> merged.putIfAbsent(ref.postId(), ref));

        return merged.values().stream()
                .sorted(NEWEST_FIRST)
                .limit(size)
                .toList();
    }

    private FeedPage assemble(long userId, List<PostRef> page, int size) {
        // 2) 확정된 글만 본문·작성자·좋아요 여부를 채운다 — 종류별로 한 번씩 묶어서 조회한다.
        List<Long> pageIds = page.stream().map(PostRef::postId).toList();
        List<PostView> views = getPostsByIdsUseCase.list(pageIds);
        Set<Long> likedPostIds = getLikedPostIdsUseCase.likedPostIds(pageIds, userId);
        Map<Long, GetUserSummaryUseCase.UserSummary> authors = getUserSummaryUseCase.getSummaries(
                views.stream().map(PostView::authorId).collect(Collectors.toSet()));

        List<FeedItem> items = views.stream()
                .filter(view -> authors.containsKey(view.authorId()))
                .map(view -> toFeedItem(view, authors.get(view.authorId()), likedPostIds))
                .toList();

        // 커서는 정렬에 쓴 참조에서 만든다. 본문 조회 사이에 글이 지워져 items가 줄어도
        // 다음 페이지가 같은 지점에서 이어진다.
        PostRef last = page.isEmpty() ? null : page.get(page.size() - 1);
        Cursor nextCursor = page.size() == size
                ? Cursor.of(Instant.ofEpochMilli(last.createdAtEpochMillis()), last.postId())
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
        for (int attempt = 0; attempt < MAX_REBUILD_ATTEMPTS; attempt++) {
            if (tryRebuild(userId, celebrityIds)) {
                return;
            }
        }
        // 재구성하는 동안 팔로우가 계속 바뀌거나 새 글이 계속 들어온다 — 이번 요청은 캐시 없이 DB에서 조립한다
        throw new CacheUnavailableException("피드 재구성 중 무효화 반복", null);
    }

    /** @return 재구성 중 팔로우 관계가 바뀌었거나 새 글의 push를 건너뛰어 결과를 버렸으면 false */
    private boolean tryRebuild(long userId, List<Long> celebrityIds) {
        String token = feedCachePort.beginRebuild(userId); // 반드시 팔로잉과 글을 읽기 전에
        Set<Long> celebrities = Set.copyOf(celebrityIds);
        List<Long> authorIds = getFollowingIdsUseCase.followingIds(userId).stream()
                .filter(id -> !celebrities.contains(id))
                .toList();
        if (authorIds.isEmpty()) {
            return true;
        }
        List<PushedPost> entries = getRecentPostRefsByAuthorsUseCase
                .recentByAuthors(authorIds, feedCacheProperties.maxSize()).stream()
                .map(ref -> new PushedPost(ref.postId(), ref.createdAtEpochMillis()))
                .toList();
        return feedCachePort.fillIfAbsent(userId, token, entries);
    }

    private FeedItem toFeedItem(PostView view, GetUserSummaryUseCase.UserSummary summary, Set<Long> likedPostIds) {
        AuthorInfo author = new AuthorInfo(summary.id(), summary.username(), summary.displayName());
        return new FeedItem(view.id(), view.content(), view.createdAt(), author,
                view.likeCount(), view.replyCount(), likedPostIds.contains(view.id()));
    }
}

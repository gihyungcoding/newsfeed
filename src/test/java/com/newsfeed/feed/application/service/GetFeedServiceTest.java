package com.newsfeed.feed.application.service;

import com.newsfeed.common.cache.CacheUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.newsfeed.common.error.ApiException;
import com.newsfeed.common.pagination.Cursor;
import com.newsfeed.engagement.application.port.in.GetLikedPostIdsUseCase;
import com.newsfeed.feed.CelebrityThresholdProperties;
import com.newsfeed.feed.FeedCacheProperties;
import com.newsfeed.feed.FeedDegradeProperties;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class GetFeedServiceTest {

    @Mock
    FeedCachePort feedCachePort;
    @Mock
    GetCelebrityFolloweesUseCase getCelebrityFolloweesUseCase;
    @Mock
    GetFollowingIdsUseCase getFollowingIdsUseCase;
    @Mock
    GetRecentPostsByAuthorUseCase getRecentPostsByAuthorUseCase;
    @Mock
    GetRecentPostRefsByAuthorsUseCase getRecentPostRefsByAuthorsUseCase;
    @Mock
    GetPostsByIdsUseCase getPostsByIdsUseCase;
    @Mock
    GetUserSummaryUseCase getUserSummaryUseCase;
    @Mock
    GetLikedPostIdsUseCase getLikedPostIdsUseCase;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    /** 본문 저장소 대역 — 테스트가 넣어둔 글만 조회된다. */
    private final Map<Long, PostView> posts = new HashMap<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // 기본값: 피드 캐시가 이미 있는 상태. 콜드 스타트 테스트만 개별적으로 덮어쓴다.
        lenient().when(feedCachePort.exists(anyLong())).thenReturn(true);
        lenient().when(feedCachePort.beginRebuild(anyLong())).thenReturn("t");
        lenient().when(feedCachePort.fillIfAbsent(anyLong(), anyString(), anyList())).thenReturn(true);
        lenient().when(getLikedPostIdsUseCase.likedPostIds(anyList(), anyLong())).thenReturn(Set.of());
        lenient().when(getPostsByIdsUseCase.list(anyList())).thenAnswer(inv -> ((List<Long>) inv.getArgument(0))
                .stream().filter(posts::containsKey).map(posts::get).toList());
        lenient().when(getUserSummaryUseCase.getSummaries(anyCollection())).thenAnswer(inv -> ((Collection<Long>) inv.getArgument(0))
                .stream().distinct().collect(Collectors.toMap(Function.identity(), this::summary)));
    }

    private GetFeedService service(int celebrityThreshold) {
        return new GetFeedService(feedCachePort, getCelebrityFolloweesUseCase, getFollowingIdsUseCase,
                getRecentPostsByAuthorUseCase, getRecentPostRefsByAuthorsUseCase, getPostsByIdsUseCase,
                getUserSummaryUseCase, getLikedPostIdsUseCase,
                new CelebrityThresholdProperties(celebrityThreshold), new FeedCacheProperties(30, 500),
                new FeedDegradeProperties(1), meterRegistry);
    }

    /** 본문 저장소에 글을 넣고, celebrity pull이 돌려줄 참조를 만든다. */
    private PostRef post(long id, long authorId, long createdAtMillis) {
        posts.put(id, new PostView(id, authorId, "content-" + id, 0, 0, Instant.ofEpochMilli(createdAtMillis)));
        return new PostRef(id, createdAtMillis);
    }

    private PushedPost pushed(long id, long authorId, long createdAtMillis) {
        post(id, authorId, createdAtMillis);
        return new PushedPost(id, createdAtMillis);
    }

    private GetUserSummaryUseCase.UserSummary summary(long authorId) {
        return new GetUserSummaryUseCase.UserSummary(authorId, "user" + authorId, "User " + authorId);
    }

    @Test
    void 피드_캐시가_없으면_celebrity를_뺀_팔로잉의_최근_글로_재구성한다() {
        given(feedCachePort.exists(1L)).willReturn(false);
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getFollowingIdsUseCase.followingIds(1L)).willReturn(List.of(2L, 9L));
        given(getRecentPostRefsByAuthorsUseCase.recentByAuthors(List.of(2L), 500))
                .willReturn(List.of(new PostRef(100L, 3000L)));
        given(feedCachePort.readPushed(1L, null, 20)).willReturn(List.of(pushed(100L, 2L, 3000L)));
        given(getRecentPostsByAuthorUseCase.recent(9L, 20)).willReturn(List.of());

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        // celebrity(9)는 조회 시점 pull로 병합되므로 재구성 대상에서 빠진다
        verify(feedCachePort).fillIfAbsent(1L, "t", List.of(new PushedPost(100L, 3000L)));
        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(100L);
    }

    @Test
    void 피드_캐시가_있으면_재구성하지_않는다() {
        given(feedCachePort.readPushed(1L, null, 20)).willReturn(List.of());
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of());

        service(1000).get(1L, null, 20);

        verify(getFollowingIdsUseCase, never()).followingIds(anyLong());
        verify(feedCachePort, never()).fillIfAbsent(anyLong(), anyString(), anyList());
    }

    @Test
    void push분과_celebrity_pull분을_작성시각_역순으로_병합한다() {
        given(feedCachePort.readPushed(1L, null, 20)).willReturn(List.of(pushed(100L, 2L, 3000L)));
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getRecentPostsByAuthorUseCase.recent(9L, 20))
                .willReturn(List.of(post(200L, 9L, 5000L))); // celebrity 포스트가 더 최신

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId)
                .containsExactly(200L, 100L); // celebrity(5000)가 더 최신이므로 먼저
    }

    @Test
    void 페이지에_실릴_글만_본문을_조회한다() {
        // push 2개 + celebrity 2개 후보 중 size=2만 남는다 — 탈락한 2개는 본문을 읽지 않아야 한다
        given(feedCachePort.readPushed(1L, null, 2))
                .willReturn(List.of(pushed(101L, 2L, 4000L), pushed(100L, 2L, 1000L)));
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getRecentPostsByAuthorUseCase.recent(9L, 2))
                .willReturn(List.of(post(201L, 9L, 5000L), post(200L, 9L, 2000L)));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 2);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(201L, 101L);
        verify(getPostsByIdsUseCase).list(List.of(201L, 101L));
        verify(getLikedPostIdsUseCase).likedPostIds(List.of(201L, 101L), 1L);
        verify(getUserSummaryUseCase).getSummaries(Set.of(9L, 2L));
    }

    @Test
    void 같은_postId가_push와_pull_양쪽에_있으면_push분을_우선하고_중복_제거한다() {
        given(feedCachePort.readPushed(1L, null, 20)).willReturn(List.of(pushed(100L, 9L, 3000L)));
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        // celebrity pull에도 같은 postId=100이 잡히는 경계 상황 (판정 시점 차이, §3.1)
        given(getRecentPostsByAuthorUseCase.recent(9L, 20)).willReturn(List.of(new PostRef(100L, 3000L)));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).postId()).isEqualTo(100L);
    }

    @Test
    void celebrity_포스트는_복합_커서_뒤의_것만_남기고_같은_밀리초는_id_역순으로_정렬한다() {
        Cursor cursor = new Cursor(5000L, 202L);
        given(feedCachePort.readPushed(1L, cursor, 20)).willReturn(List.of());
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getRecentPostsByAuthorUseCase.recent(9L, 20)).willReturn(List.of(
                post(200L, 9L, 6000L), // 커서보다 최신 → 제외
                post(203L, 9L, 5000L), // 같은 밀리초, id가 커서보다 큼(이미 본 쪽) → 제외
                post(199L, 9L, 4000L), // 커서보다 과거 → 포함
                post(201L, 9L, 5000L)  // 같은 밀리초, id가 커서보다 작음 → 포함
        ));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, cursor, 20);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(201L, 199L);
    }

    @Test
    void 결과가_요청_size와_같으면_nextCursor를_채운다() {
        given(feedCachePort.readPushed(1L, null, 1)).willReturn(List.of(pushed(100L, 2L, 3000L)));
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of());

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 1);

        assertThat(page.nextCursor()).isEqualTo(new Cursor(3000L, 100L));
    }

    @Test
    void 본문_조회_사이에_글이_지워져도_커서는_정렬에_쓴_참조에서_만든다() {
        // 피드 인덱스에는 남아 있지만 본문은 이미 지워진 글
        given(feedCachePort.readPushed(1L, null, 2))
                .willReturn(List.of(pushed(101L, 2L, 4000L), new PushedPost(100L, 3000L)));
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of());

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 2);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(101L);
        assertThat(page.nextCursor()).isEqualTo(new Cursor(3000L, 100L)); // 다음 페이지가 끊기지 않는다
    }

    @Test
    void 피드_캐시를_쓸_수_없으면_팔로잉_전원의_글을_DB에서_모아_같은_형식으로_돌려준다() {
        given(feedCachePort.exists(1L)).willThrow(new CacheUnavailableException("down", null));
        given(getFollowingIdsUseCase.followingIds(1L)).willReturn(List.of(2L, 9L));
        post(100L, 2L, 3000L);
        post(200L, 9L, 5000L); // celebrity도 같은 쿼리로 함께 모인다
        given(getRecentPostRefsByAuthorsUseCase.recentByAuthors(List.of(2L, 9L), null, 20))
                .willReturn(List.of(new PostRef(200L, 5000L), new PostRef(100L, 3000L)));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(200L, 100L);
        verify(getCelebrityFolloweesUseCase, never()).celebrityFolloweeIds(anyLong(), anyInt());
        assertThat(meterRegistry.get("newsfeed.feed.degraded").tag("result", "db").counter().count()).isEqualTo(1);
    }

    @Test
    void DB_대체_조회가_상한만큼_진행_중이면_기다리지_않고_503을_돌려준다() throws Exception {
        given(feedCachePort.exists(anyLong())).willThrow(new CacheUnavailableException("down", null));
        CountDownLatch inFallback = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        given(getFollowingIdsUseCase.followingIds(1L)).willAnswer(inv -> {
            inFallback.countDown();
            release.await();
            return List.of();
        });
        GetFeedService service = service(1000); // 상한 1

        Thread first = new Thread(() -> service.get(1L, null, 20));
        first.start();
        inFallback.await();
        try {
            assertThatThrownBy(() -> service.get(2L, null, 20))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo("FEED_TEMPORARILY_UNAVAILABLE"));
            assertThat(meterRegistry.get("newsfeed.feed.degraded").tag("result", "rejected").counter().count()).isEqualTo(1);
        } finally {
            release.countDown();
            first.join();
        }
    }

    @Test
    void 재구성_중_팔로우가_바뀌면_새_토큰으로_팔로잉을_다시_읽어_재구성한다() {
        given(feedCachePort.exists(1L)).willReturn(false);
        given(feedCachePort.beginRebuild(1L)).willReturn("old", "new");
        given(getFollowingIdsUseCase.followingIds(1L)).willReturn(List.of(2L), List.of(2L, 3L));
        given(getRecentPostRefsByAuthorsUseCase.recentByAuthors(anyList(), anyInt())).willReturn(List.of());
        given(feedCachePort.fillIfAbsent(1L, "old", List.of())).willReturn(false);

        service(1000).get(1L, null, 20);

        verify(feedCachePort).fillIfAbsent(1L, "new", List.of());
        verify(getRecentPostRefsByAuthorsUseCase).recentByAuthors(List.of(2L, 3L), 500);
    }
}

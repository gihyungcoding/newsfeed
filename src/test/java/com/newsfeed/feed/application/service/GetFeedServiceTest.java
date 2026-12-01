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
import com.newsfeed.post.application.port.in.GetRecentPostRefsByAuthorsUseCase.PostRef;
import com.newsfeed.post.application.port.in.GetRecentPostsByAuthorUseCase;
import com.newsfeed.user.application.port.in.GetCelebrityFolloweesUseCase;
import com.newsfeed.user.application.port.in.GetFollowingIdsUseCase;
import com.newsfeed.user.application.port.in.GetUserSummaryUseCase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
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

    @BeforeEach
    void setUp() {
        // 기본값: 피드 캐시가 이미 있는 상태. 콜드 스타트 테스트만 개별적으로 덮어쓴다.
        lenient().when(feedCachePort.exists(anyLong())).thenReturn(true);
        lenient().when(getLikedPostIdsUseCase.likedPostIds(anyList(), anyLong())).thenReturn(Set.of());
    }

    private GetFeedService service(int celebrityThreshold) {
        return new GetFeedService(feedCachePort, getCelebrityFolloweesUseCase, getFollowingIdsUseCase,
                getRecentPostsByAuthorUseCase, getRecentPostRefsByAuthorsUseCase, getPostsByIdsUseCase,
                getUserSummaryUseCase, getLikedPostIdsUseCase,
                new CelebrityThresholdProperties(celebrityThreshold), new FeedCacheProperties(30, 500));
    }

    @Test
    void 피드_캐시가_없으면_celebrity를_뺀_팔로잉의_최근_글로_재구성한다() {
        given(feedCachePort.exists(1L)).willReturn(false);
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getFollowingIdsUseCase.followingIds(1L)).willReturn(List.of(2L, 9L));
        given(getRecentPostRefsByAuthorsUseCase.recentByAuthors(List.of(2L), 500))
                .willReturn(List.of(new PostRef(100L, 3000L)));
        given(feedCachePort.readPushed(1L, null, 20)).willReturn(List.of(new PushedPost(100L, 3000L)));
        given(getPostsByIdsUseCase.list(List.of(100L))).willReturn(List.of(post(100L, 2L, 3000L)));
        given(getRecentPostsByAuthorUseCase.recent(9L, 20)).willReturn(List.of());
        given(getUserSummaryUseCase.getSummary(2L)).willReturn(summary(2L));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        // celebrity(9)는 조회 시점 pull로 병합되므로 재구성 대상에서 빠진다
        verify(feedCachePort).fillIfAbsent(1L, List.of(new PushedPost(100L, 3000L)));
        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(100L);
    }

    @Test
    void 피드_캐시가_있으면_재구성하지_않는다() {
        given(feedCachePort.readPushed(1L, null, 20)).willReturn(List.of());
        given(getPostsByIdsUseCase.list(List.of())).willReturn(List.of());
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of());

        service(1000).get(1L, null, 20);

        verify(getFollowingIdsUseCase, never()).followingIds(anyLong());
        verify(feedCachePort, never()).fillIfAbsent(anyLong(), anyList());
    }

    private PostView post(long id, long authorId, long createdAtMillis) {
        return new PostView(id, authorId, "content-" + id, 0, 0, Instant.ofEpochMilli(createdAtMillis));
    }

    private GetUserSummaryUseCase.UserSummary summary(long authorId) {
        return new GetUserSummaryUseCase.UserSummary(authorId, "user" + authorId, "User " + authorId);
    }

    @Test
    void push분과_celebrity_pull분을_작성시각_역순으로_병합한다() {
        given(feedCachePort.readPushed(1L, null, 20))
                .willReturn(List.of(new PushedPost(100L, 3000L)));
        given(getPostsByIdsUseCase.list(List.of(100L)))
                .willReturn(List.of(post(100L, 2L, 3000L)));

        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getRecentPostsByAuthorUseCase.recent(9L, 20))
                .willReturn(List.of(post(200L, 9L, 5000L))); // celebrity 포스트가 더 최신

        given(getUserSummaryUseCase.getSummary(2L)).willReturn(summary(2L));
        given(getUserSummaryUseCase.getSummary(9L)).willReturn(summary(9L));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId)
                .containsExactly(200L, 100L); // celebrity(5000)가 더 최신이므로 먼저
    }

    @Test
    void 같은_postId가_push와_pull_양쪽에_있으면_push분을_우선하고_중복_제거한다() {
        given(feedCachePort.readPushed(1L, null, 20))
                .willReturn(List.of(new PushedPost(100L, 3000L)));
        given(getPostsByIdsUseCase.list(List.of(100L)))
                .willReturn(List.of(post(100L, 9L, 3000L)));

        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        // celebrity pull에도 같은 postId=100이 잡히는 경계 상황 (판정 시점 차이, §3.1)
        given(getRecentPostsByAuthorUseCase.recent(9L, 20)).willReturn(List.of(post(100L, 9L, 3000L)));

        given(getUserSummaryUseCase.getSummary(9L)).willReturn(summary(9L));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 20);

        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).postId()).isEqualTo(100L);
    }

    @Test
    void celebrity_포스트는_복합_커서_뒤의_것만_남기고_같은_밀리초는_id_역순으로_정렬한다() {
        Cursor cursor = new Cursor(5000L, 202L);
        given(feedCachePort.readPushed(1L, cursor, 20)).willReturn(List.of());
        given(getPostsByIdsUseCase.list(List.of())).willReturn(List.of());
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of(9L));
        given(getRecentPostsByAuthorUseCase.recent(9L, 20)).willReturn(List.of(
                post(200L, 9L, 6000L), // 커서보다 최신 → 제외
                post(203L, 9L, 5000L), // 같은 밀리초, id가 커서보다 큼(이미 본 쪽) → 제외
                post(199L, 9L, 4000L), // 커서보다 과거 → 포함
                post(201L, 9L, 5000L)  // 같은 밀리초, id가 커서보다 작음 → 포함
        ));
        given(getUserSummaryUseCase.getSummary(9L)).willReturn(summary(9L));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, cursor, 20);

        assertThat(page.items()).extracting(GetFeedUseCase.FeedItem::postId).containsExactly(201L, 199L);
    }

    @Test
    void 결과가_요청_size와_같으면_nextCursor를_채운다() {
        given(feedCachePort.readPushed(1L, null, 1))
                .willReturn(List.of(new PushedPost(100L, 3000L)));
        given(getPostsByIdsUseCase.list(List.of(100L))).willReturn(List.of(post(100L, 2L, 3000L)));
        given(getCelebrityFolloweesUseCase.celebrityFolloweeIds(1L, 1000)).willReturn(List.of());
        given(getUserSummaryUseCase.getSummary(2L)).willReturn(summary(2L));

        GetFeedUseCase.FeedPage page = service(1000).get(1L, null, 1);

        assertThat(page.nextCursor()).isEqualTo(new Cursor(3000L, 100L));
    }
}

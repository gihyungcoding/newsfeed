package com.newsfeed.cache;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.engagement.application.port.in.CreateReplyUseCase;
import com.newsfeed.engagement.application.port.in.GetLikedPostIdsUseCase;
import com.newsfeed.engagement.application.port.in.GetRepliesUseCase;
import com.newsfeed.engagement.application.port.in.LikePostUseCase;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import com.newsfeed.post.application.port.in.GetPostsByIdsUseCase.PostView;
import com.newsfeed.post.application.port.in.GetRecentPostsByAuthorUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 컬렉션형 캐시(Set / Sorted Set)가 "완전한 목록"이라고 믿어도 되는 상태인지 검증한다.
 *
 * <p>카운터 캐시는 "키가 있을 때만 증분"해서, 만료 후의 쓰기가 틀린 값을 만들지 않는다.
 * 컬렉션 캐시도 같은 보장이 필요하다 — 만료된 뒤 첫 쓰기가 원소 1개짜리 키를 새로 만들면,
 * 읽는 쪽은 그것을 완전한 목록으로 믿고 나머지 원소를 잃어버린다.
 *
 * <p>TTL 만료는 실제 시간을 기다리는 대신 키를 지워서 결정적으로 재현한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CollectionCacheExpiryIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    LikePostUseCase likePostUseCase;
    @Autowired
    GetLikedPostIdsUseCase getLikedPostIdsUseCase;
    @Autowired
    GetRecentPostsByAuthorUseCase getRecentPostsByAuthorUseCase;
    @Autowired
    CreateReplyUseCase createReplyUseCase;
    @Autowired
    GetRepliesUseCase getRepliesUseCase;
    @Autowired
    ProcessPostCreatedUseCase processPostCreatedUseCase;

    // --- 멤버십: post-likers ---

    @Test
    void 좋아요_캐시가_만료된_뒤_다른_사용자가_좋아요해도_기존_좋아요는_유지된다() throws Exception {
        long author = createUser(mockMvc, "cc-like-author", "Author");
        long first = createUser(mockMvc, "cc-like-first", "First");
        long second = createUser(mockMvc, "cc-like-second", "Second");
        long postId = createPost(mockMvc, author, "likers");

        likePostUseCase.like(postId, first);
        expire(RedisKeys.postLikers(postId));
        likePostUseCase.like(postId, second);

        assertThat(getLikedPostIdsUseCase.likedPostIds(List.of(postId), first)).containsExactly(postId);
    }

    // --- 시간순 인덱스: author-posts ---

    @Test
    void 작성자_포스트_캐시가_만료된_뒤_새_글을_써도_이전_글이_사라지지_않는다() throws Exception {
        long author = createUser(mockMvc, "cc-author-expiry", "Author");
        long p1 = createPost(mockMvc, author, "a1");
        long p2 = createPost(mockMvc, author, "a2");

        expire(RedisKeys.authorPosts(author));
        long p3 = createPost(mockMvc, author, "a3");

        assertThat(getRecentPostsByAuthorUseCase.recent(author, 20))
                .extracting(PostView::id).containsExactlyInAnyOrder(p1, p2, p3);
    }

    @Test
    void 작은_페이지로_재구성된_작성자_포스트_캐시를_큰_페이지가_믿지_않는다() throws Exception {
        long author = createUser(mockMvc, "cc-author-rebuild", "Author");
        long p1 = createPost(mockMvc, author, "b1");
        long p2 = createPost(mockMvc, author, "b2");
        long p3 = createPost(mockMvc, author, "b3");

        expire(RedisKeys.authorPosts(author));
        getRecentPostsByAuthorUseCase.recent(author, 1); // 콜드 스타트 재구성이 1건만으로 일어난다

        assertThat(getRecentPostsByAuthorUseCase.recent(author, 20))
                .extracting(PostView::id).containsExactlyInAnyOrder(p1, p2, p3);
    }

    // --- 시간순 인덱스: post-replies ---

    @Test
    void 답글_캐시가_만료된_뒤_새_답글을_달아도_이전_답글이_사라지지_않는다() throws Exception {
        long author = createUser(mockMvc, "cc-reply-expiry", "Author");
        long postId = createPost(mockMvc, author, "replies");
        reply(postId, author, "r1");
        reply(postId, author, "r2");

        expire(RedisKeys.postReplies(postId));
        reply(postId, author, "r3");

        assertThat(getRepliesUseCase.list(postId, null, 20).items()).hasSize(3);
    }

    @Test
    void 작은_페이지로_재구성된_답글_캐시를_큰_페이지가_믿지_않는다() throws Exception {
        long author = createUser(mockMvc, "cc-reply-rebuild", "Author");
        long postId = createPost(mockMvc, author, "replies");
        reply(postId, author, "r1");
        reply(postId, author, "r2");
        reply(postId, author, "r3");

        expire(RedisKeys.postReplies(postId));
        getRepliesUseCase.list(postId, null, 1); // 콜드 스타트 재구성이 1건만으로 일어난다

        assertThat(getRepliesUseCase.list(postId, null, 20).items()).hasSize(3);
    }

    // --- 시간순 인덱스: feed ---

    @Test
    void 피드_캐시가_만료된_뒤_팬아웃이_와도_이전_피드가_사라지지_않는다() throws Exception {
        long alice = createUser(mockMvc, "cc-feed-alice", "Alice");
        long bob = createUser(mockMvc, "cc-feed-bob", "Bob");
        follow(bob, alice);
        long p1 = createPost(mockMvc, alice, "f1");
        awaitFeedContains(bob, p1);

        expire(RedisKeys.feed(bob));
        long p2 = createPost(mockMvc, alice, "f2");
        // 비동기 컨슈머를 기다리지 않고 팬아웃을 동기로 실행해 순서를 결정적으로 만든다
        processPostCreatedUseCase.handle(p2, alice, Instant.now());

        assertThat(fetchFeed(bob)).contains("\"postId\":" + p1).contains("\"postId\":" + p2);
    }

    @Test
    void 피드_캐시가_만료되면_DB에서_재구성한다() throws Exception {
        long alice = createUser(mockMvc, "cc-cold-alice", "Alice");
        long bob = createUser(mockMvc, "cc-cold-bob", "Bob");
        follow(bob, alice);
        long p1 = createPost(mockMvc, alice, "c1");
        awaitFeedContains(bob, p1);

        expire(RedisKeys.feed(bob));

        assertThat(fetchFeed(bob)).contains("\"postId\":" + p1);
    }

    // --- helpers ---

    private void expire(String key) {
        redisTemplate.delete(key);
    }

    private void reply(long postId, long authorId, String content) {
        createReplyUseCase.create(new CreateReplyUseCase.Command(postId, authorId, content));
    }

    private void follow(long follower, long target) throws Exception {
        mockMvc.perform(post("/api/users/{id}/follow", target).header("X-USER-ID", follower))
                .andExpect(status().isNoContent());
    }

    private String fetchFeed(long userId) throws Exception {
        return mockMvc.perform(get("/api/feed").header("X-USER-ID", userId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private void awaitFeedContains(long userId, long postId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            if (fetchFeed(userId).contains("\"postId\":" + postId)) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("피드에 postId=" + postId + "가 나타나지 않았습니다");
    }
}

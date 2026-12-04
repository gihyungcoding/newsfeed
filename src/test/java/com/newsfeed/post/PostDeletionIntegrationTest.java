package com.newsfeed.post;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import com.newsfeed.post.application.port.out.PostCachePort;
import com.newsfeed.post.domain.Post;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static com.newsfeed.support.ApiFixtures.followAndSettle;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 글 삭제의 명세. 글은 작성 즉시 팔로워 수천 명의 피드 캐시, 본문 캐시, 작성자별 캐시로 복사된다.
 * 삭제는 그 사본들이 어디에 남아 있든 사용자에게 다시 보이지 않아야 한다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class PostDeletionIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    ProcessPostCreatedUseCase processPostCreatedUseCase;
    @Autowired
    PostCachePort postCache;

    @Test
    void 이미_팔로워_피드에_퍼진_글도_삭제하면_즉시_보이지_않는다() throws Exception {
        long author = createUser(mockMvc, "del-author", "Author");
        long follower = followerOf(author, "del-follower");
        long postId = createPost(mockMvc, author, "곧 지울 글");
        awaitFeedContains(follower, postId); // 팔로워 피드 캐시와 본문 캐시에 퍼진 상태

        assertThat(authorPosts(author)).contains("\"id\":" + postId + ",");

        deletePost(author, postId).andExpect(status().isNoContent());

        assertThat(feed(follower)).doesNotContain(idOf(postId));
        // 작성자 목록 응답의 글 식별자는 피드와 달리 "id"다
        assertThat(authorPosts(author)).doesNotContain("\"id\":" + postId + ",");
    }

    @Test
    void 팬아웃이_삭제보다_늦게_도착해도_보이지_않는다() throws Exception {
        long author = createUser(mockMvc, "del-late-author", "Author");
        long follower = followerOf(author, "del-late-follower");
        long first = createPost(mockMvc, author, "피드 키를 만드는 글");
        awaitFeedContains(follower, first);
        long postId = createPost(mockMvc, author, "삭제 후 팬아웃이 도착할 글");

        deletePost(author, postId).andExpect(status().isNoContent());
        // outbox 재전송·컨슈머 재처리로 삭제 뒤에 같은 이벤트가 다시 처리되는 경우
        processPostCreatedUseCase.handle(postId, author, Instant.now());

        assertThat(feed(follower)).doesNotContain(idOf(postId));
    }

    @Test
    void 삭제_직전에_읽던_요청이_본문_캐시를_다시_채워도_되살아나지_않는다() throws Exception {
        long author = createUser(mockMvc, "del-race-author", "Author");
        long follower = followerOf(author, "del-race-follower");
        long postId = createPost(mockMvc, author, "경쟁 조건");
        awaitFeedContains(follower, postId);

        deletePost(author, postId).andExpect(status().isNoContent());
        // 삭제 커밋 전에 DB에서 읽은 요청이, 삭제 후에 본문 캐시를 채우는 경우 (look-aside의 고전적 경쟁)
        postCache.saveAll(List.of(new Post(postId, author, "경쟁 조건", Instant.now())));

        assertThat(feed(follower)).doesNotContain(idOf(postId));
    }

    @Test
    void 페이지_중간의_글이_삭제돼도_페이지네이션이_끊기지_않는다() throws Exception {
        long author = createUser(mockMvc, "del-page-author", "Author");
        long follower = followerOf(author, "del-page-follower");
        long p1 = createPost(mockMvc, author, "p1");
        long p2 = createPost(mockMvc, author, "p2");
        long p3 = createPost(mockMvc, author, "p3");
        awaitFeedContains(follower, p3);
        awaitFeedContains(follower, p1);

        deletePost(author, p2).andExpect(status().isNoContent());

        assertThat(collectFeedPages(follower)).containsExactly(p3, p1);
    }

    @Test
    void 삭제된_글에는_좋아요와_답글을_달_수_없다() throws Exception {
        long author = createUser(mockMvc, "del-react-author", "Author");
        long reader = createUser(mockMvc, "del-react-reader", "Reader");
        long postId = createPost(mockMvc, author, "삭제됨");
        deletePost(author, postId).andExpect(status().isNoContent());

        mockMvc.perform(post("/api/posts/{id}/like", postId).header("X-USER-ID", reader))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/posts/{id}/replies", postId).header("X-USER-ID", reader)
                        .contentType("application/json").content("{\"content\":\"답글\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void 작성자만_삭제할_수_있고_다시_삭제해도_같은_결과다() throws Exception {
        long author = createUser(mockMvc, "del-auth-author", "Author");
        long other = createUser(mockMvc, "del-auth-other", "Other");
        long postId = createPost(mockMvc, author, "내 글");

        deletePost(other, postId).andExpect(status().isForbidden());
        deletePost(author, 999_999_999L).andExpect(status().isNotFound());
        deletePost(author, postId).andExpect(status().isNoContent());
        deletePost(author, postId).andExpect(status().isNoContent()); // 멱등 — 재시도해도 안전
    }

    // --- helpers ---

    private org.springframework.test.web.servlet.ResultActions deletePost(long userId, long postId) throws Exception {
        return mockMvc.perform(delete("/api/posts/{id}", postId).header("X-USER-ID", userId));
    }

    private long followerOf(long author, String username) throws Exception {
        long follower = createUser(mockMvc, username, "Follower");
        followAndSettle(mockMvc, redisTemplate, follower, author);
        return follower;
    }

    private String feed(long userId) throws Exception {
        return mockMvc.perform(get("/api/feed").header("X-USER-ID", userId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String authorPosts(long author) throws Exception {
        return mockMvc.perform(get("/api/users/{id}/posts", author).header("X-USER-ID", author))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private String idOf(long postId) {
        return "\"postId\":" + postId + ",";
    }

    private List<Long> collectFeedPages(long userId) throws Exception {
        List<Long> seen = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 10; page++) {
            var request = get("/api/feed").header("X-USER-ID", userId).param("size", "1");
            if (cursor != null) {
                request = request.param("cursor", cursor);
            }
            String body = mockMvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            Matcher ids = Pattern.compile("\"postId\":(\\d+),").matcher(body);
            while (ids.find()) {
                seen.add(Long.parseLong(ids.group(1)));
            }
            Matcher next = Pattern.compile("\"nextCursor\":\"([^\"]+)\"").matcher(body);
            if (!next.find()) {
                return seen;
            }
            cursor = next.group(1);
        }
        throw new AssertionError("페이지가 끝나지 않습니다: " + seen);
    }

    private void awaitFeedContains(long userId, long postId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            if (feed(userId).contains(idOf(postId))) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("피드에 postId=" + postId + "가 나타나지 않았습니다");
    }
}

package com.newsfeed.pagination;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 같은 밀리초에 작성된 항목들이 페이지 경계에 걸려도 커서 페이지네이션이 하나도 빠뜨리지 않는지 검증한다.
 *
 * <p>작성시각만으로 정렬·커서를 만들면 정렬 키가 고유하지 않다. 페이지가 같은 밀리초 묶음의 중간에서
 * 끊기면, 다음 페이지 조건("작성시각 < 커서")이 그 밀리초의 나머지를 통째로 건너뛴다.
 *
 * <p>같은 밀리초는 DB의 created_at을 같은 값으로 맞춰 결정적으로 만든다. 그 뒤 size=1로 끝까지
 * 넘겨 모든 항목이 정확히 한 번씩 나오는지 본다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class SameMillisecondPaginationIntegrationTest {

    private static final Pattern NEXT_CURSOR = Pattern.compile("\"nextCursor\":(?:\"([^\"]*)\"|(\\d+)|null)");

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbcTemplate;
    @Autowired
    StringRedisTemplate redisTemplate;

    @Test
    void 작성자_포스트_목록에서_같은_밀리초_포스트가_누락되지_않는다() throws Exception {
        long author = createUser(mockMvc, "ms-posts-author", "Author");
        List<Long> postIds = List.of(
                createPost(mockMvc, author, "p1"), createPost(mockMvc, author, "p2"), createPost(mockMvc, author, "p3"));
        alignCreatedAt("posts", postIds);

        List<Long> seen = pageThrough(() -> get("/api/users/{id}/posts", author).header("X-USER-ID", author), "id");

        assertThat(seen).containsExactlyInAnyOrderElementsOf(postIds);
    }

    @Test
    void 답글_목록에서_같은_밀리초_답글이_누락되지_않는다() throws Exception {
        long author = createUser(mockMvc, "ms-replies-author", "Author");
        long postId = createPost(mockMvc, author, "post");
        List<Long> replyIds = new ArrayList<>();
        for (String content : List.of("r1", "r2", "r3")) {
            String body = mockMvc.perform(post("/api/posts/{id}/replies", postId).header("X-USER-ID", author)
                            .contentType("application/json").content("{\"content\":\"" + content + "\"}"))
                    .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
            replyIds.add(Long.parseLong(body.replaceAll(".*\"id\":(\\d+).*", "$1")));
        }
        alignCreatedAt("replies", replyIds);
        redisTemplate.delete(RedisKeys.postReplies(postId)); // 캐시가 있다면 DB의 정렬로 다시 채우게 한다

        List<Long> seen = pageThrough(() -> get("/api/posts/{id}/replies", postId).header("X-USER-ID", author), "id");

        assertThat(seen).containsExactlyInAnyOrderElementsOf(replyIds);
    }

    @Test
    void 피드에서_같은_밀리초_포스트가_누락되지_않는다() throws Exception {
        long alice = createUser(mockMvc, "ms-feed-alice", "Alice");
        long bob = createUser(mockMvc, "ms-feed-bob", "Bob");
        List<Long> postIds = List.of(
                createPost(mockMvc, alice, "f1"), createPost(mockMvc, alice, "f2"), createPost(mockMvc, alice, "f3"));
        alignCreatedAt("posts", postIds);
        // DB의 작성시각을 바꿨으므로 원래 시각을 담고 있는 포스트 본문 캐시도 무효화한다
        postIds.forEach(id -> redisTemplate.delete(RedisKeys.post(id)));
        // 팔로우 전에 발행된 글들의 팬아웃 이벤트가 소비될 시간을 준다. 팔로우 이후에 소비되면
        // 원래(서로 다른) 작성시각으로 피드에 들어가 같은 밀리초 상황이 깨질 수 있다.
        Thread.sleep(1500);
        mockMvc.perform(post("/api/users/{id}/follow", alice).header("X-USER-ID", bob))
                .andExpect(status().isNoContent());
        redisTemplate.delete(RedisKeys.feed(bob)); // 첫 조회가 DB(같은 created_at)에서 피드를 재구성하게 한다

        List<Long> seen = pageThrough(() -> get("/api/feed").header("X-USER-ID", bob), "postId");

        assertThat(seen).containsExactlyInAnyOrderElementsOf(postIds);
    }

    /** 주어진 행들의 created_at을 첫 행의 값으로 맞춘다 (같은 밀리초 작성 재현). */
    private void alignCreatedAt(String table, List<Long> ids) {
        Object createdAt = jdbcTemplate.queryForObject(
                "select created_at from " + table + " where id = ?", Object.class, ids.get(0));
        for (Long id : ids.subList(1, ids.size())) {
            jdbcTemplate.update("update " + table + " set created_at = ? where id = ?", createdAt, id);
        }
    }

    /** size=1로 nextCursor를 따라 끝까지 넘기며 idField 값을 모은다. 무한 루프 방지를 위해 최대 10페이지. */
    private List<Long> pageThrough(Supplier<MockHttpServletRequestBuilder> newRequest, String idField) throws Exception {
        Pattern idPattern = Pattern.compile("\"" + idField + "\":(\\d+)");
        List<Long> seen = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 10; page++) {
            // 빌더는 param이 누적되므로 페이지마다 새로 만든다
            MockHttpServletRequestBuilder request = newRequest.get().param("size", "1");
            if (cursor != null) {
                request = request.param("cursor", cursor);
            }
            String body = mockMvc.perform(request).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            Matcher ids = idPattern.matcher(body);
            while (ids.find()) {
                seen.add(Long.parseLong(ids.group(1)));
            }
            Matcher next = NEXT_CURSOR.matcher(body);
            cursor = next.find() ? (next.group(1) != null ? next.group(1) : next.group(2)) : null;
            if (cursor == null) {
                break;
            }
        }
        return seen;
    }
}

package com.newsfeed.cache;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.engagement.application.port.in.GetRepliesUseCase;
import com.newsfeed.engagement.application.port.out.ReplyRepositoryPort;
import com.newsfeed.engagement.domain.Reply;
import com.newsfeed.post.application.port.in.GetRecentPostsByAuthorUseCase;
import com.newsfeed.post.application.port.in.PostRef;
import com.newsfeed.post.application.port.out.PostRepositoryPort;
import com.newsfeed.post.domain.Post;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static com.newsfeed.support.ApiFixtures.createPost;
import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 피드 외의 시간순 인덱스(author-posts, post-replies)에서, 재구성이 DB를 읽은 뒤 채우기 전에 새 항목이
 * 커밋되는 경우. 새 항목의 추가는 키가 없어 건너뛰고, 재구성 결과에도 없다 (케이스 11과 같은 창).
 *
 * <p>저장소의 DB 읽기가 끝난 직후에 실제 API로 글·답글을 쓴다. 커밋 후 캐시 갱신까지 실제 경로를 탄다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CollectionCacheRebuildRaceIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    StringRedisTemplate redisTemplate;
    @Autowired
    GetRecentPostsByAuthorUseCase getRecentPostsByAuthorUseCase;
    @Autowired
    GetRepliesUseCase getRepliesUseCase;
    @MockitoSpyBean
    PostRepositoryPort postRepository;
    @MockitoSpyBean
    ReplyRepositoryPort replyRepository;

    @Test
    void 작성자_글_캐시를_재구성하는_사이에_쓴_글이_캐시에서_빠지지_않는다() throws Exception {
        long author = createUser(mockMvc, "rr-author", "Author");
        long old = createPost(mockMvc, author, "재구성 전");
        redisTemplate.delete(RedisKeys.authorPosts(author)); // 캐시 만료
        AtomicLong during = new AtomicLong();
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<Post> read = (List<Post>) inv.callRealMethod();
            reset(postRepository); // 한 번만 끼어든다
            during.set(createPost(mockMvc, author, "재구성 중")); // 커밋 → 캐시 추가는 키가 없어 건너뜀
            return read;
        }).when(postRepository).findByAuthor(eq(author), any(), anyInt());

        getRecentPostsByAuthorUseCase.recent(author, 20); // 재구성

        // 다음 조회가 캐시로 답하든 다시 재구성하든, 재구성 중에 쓴 글이 있어야 한다
        assertThat(getRecentPostsByAuthorUseCase.recent(author, 20))
                .extracting(PostRef::postId).contains(old, during.get());
    }

    @Test
    void 답글_캐시를_재구성하는_사이에_쓴_답글이_캐시에서_빠지지_않는다() throws Exception {
        long user = createUser(mockMvc, "rr-replier", "Replier");
        long postId = createPost(mockMvc, user, "글");
        long old = createReply(user, postId, "재구성 전");
        redisTemplate.delete(RedisKeys.postReplies(postId));
        AtomicLong during = new AtomicLong();
        doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            List<Reply> read = (List<Reply>) inv.callRealMethod();
            reset(replyRepository);
            during.set(createReply(user, postId, "재구성 중"));
            return read;
        }).when(replyRepository).findByPost(eq(postId), any(), anyInt());

        getRepliesUseCase.list(postId, null, 20);

        assertThat(getRepliesUseCase.list(postId, null, 20).items())
                .extracting(Reply::id).contains(old, during.get());
    }

    private long createReply(long authorId, long postId, String content) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/posts/{id}/replies", postId)
                        .header("X-USER-ID", authorId)
                        .contentType("application/json")
                        .content("{\"content\":\"%s\"}".formatted(content)))
                .andExpect(status().isCreated())
                .andReturn();
        return Long.parseLong(result.getResponse().getContentAsString().replaceAll(".*\"id\":(\\d+).*", "$1"));
    }
}

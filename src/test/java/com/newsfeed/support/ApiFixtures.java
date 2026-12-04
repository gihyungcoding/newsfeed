package com.newsfeed.support;

import com.newsfeed.common.cache.RedisKeys;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 통합 테스트들이 공통으로 쓰는 "사용자/포스트 만들고 ID 받기" 헬퍼. */
public final class ApiFixtures {

    private ApiFixtures() {
    }

    public static long createUser(MockMvc mockMvc, String username, String displayName) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/users")
                        .contentType("application/json")
                        .content("{\"username\":\"%s\",\"displayName\":\"%s\"}".formatted(username, displayName)))
                .andExpect(status().isCreated())
                .andReturn();
        return extractId(result);
    }

    public static long createPost(MockMvc mockMvc, long authorId, String content) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/posts")
                        .header("X-USER-ID", authorId)
                        .contentType("application/json")
                        .content("{\"content\":\"%s\"}".formatted(content)))
                .andExpect(status().isCreated())
                .andReturn();
        return extractId(result);
    }

    /**
     * 팔로우하고, 그로 인한 피드 무효화(비동기)가 끝날 때까지 기다린다. 피드 캐시 키를 직접 만들거나 들여다보는
     * 테스트가 쓴다 — 기다리지 않으면 늦게 온 무효화가 준비해 둔 키를 지운다.
     */
    public static void followAndSettle(MockMvc mockMvc, StringRedisTemplate redisTemplate, long follower, long target)
            throws Exception {
        String key = RedisKeys.feedToken(follower);
        String before = redisTemplate.opsForValue().get(key);
        mockMvc.perform(post("/api/users/{id}/follow", target).header("X-USER-ID", follower))
                .andExpect(status().isNoContent());
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (Objects.equals(before, redisTemplate.opsForValue().get(key))) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("팔로우에 따른 피드 무효화가 처리되지 않았습니다: " + follower);
            }
            Thread.sleep(50);
        }
    }

    private static long extractId(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        return Long.parseLong(body.replaceAll(".*\"id\":(\\d+).*", "$1"));
    }
}

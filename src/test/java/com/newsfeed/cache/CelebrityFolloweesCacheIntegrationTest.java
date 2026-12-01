package com.newsfeed.cache;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.user.application.port.in.GetCelebrityFolloweesUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import static com.newsfeed.support.ApiFixtures.createUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * celebrity 판정 결과 캐시는 "다른 사람의 팔로워 수 변화"로는 무효화되지 않지만(TTL로 수렴),
 * "내 팔로우 변경"은 즉시 반영되어야 한다. threshold=0이면 팔로워가 1명 이상인 사람이 celebrity다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class CelebrityFolloweesCacheIntegrationTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    GetCelebrityFolloweesUseCase getCelebrityFolloweesUseCase;

    @Test
    void 내가_팔로우하거나_언팔로우하면_캐시된_판정이_바로_바뀐다() throws Exception {
        long celebrity = createUser(mockMvc, "cf-celeb", "Celeb");
        long fan = createUser(mockMvc, "cf-fan", "Fan");

        // "팔로우한 celebrity 없음"이 캐시에 남는다
        assertThat(getCelebrityFolloweesUseCase.celebrityFolloweeIds(fan, 0)).isEmpty();

        mockMvc.perform(post("/api/users/{id}/follow", celebrity).header("X-USER-ID", fan))
                .andExpect(status().isNoContent());
        assertThat(getCelebrityFolloweesUseCase.celebrityFolloweeIds(fan, 0)).containsExactly(celebrity);

        mockMvc.perform(delete("/api/users/{id}/follow", celebrity).header("X-USER-ID", fan))
                .andExpect(status().isNoContent());
        assertThat(getCelebrityFolloweesUseCase.celebrityFolloweeIds(fan, 0)).isEmpty();
    }

    @Test
    void 임계값이_바뀌면_이전_기준으로_저장된_결과를_쓰지_않는다() throws Exception {
        long celebrity = createUser(mockMvc, "cf-th-celeb", "Celeb");
        long fan = createUser(mockMvc, "cf-th-fan", "Fan");
        mockMvc.perform(post("/api/users/{id}/follow", celebrity).header("X-USER-ID", fan))
                .andExpect(status().isNoContent());

        assertThat(getCelebrityFolloweesUseCase.celebrityFolloweeIds(fan, 0)).containsExactly(celebrity);
        // 팔로워 1명은 임계값 1을 넘지 않는다 — threshold 0으로 캐시된 결과를 재사용하면 틀린다
        assertThat(getCelebrityFolloweesUseCase.celebrityFolloweeIds(fan, 1)).isEmpty();
    }
}

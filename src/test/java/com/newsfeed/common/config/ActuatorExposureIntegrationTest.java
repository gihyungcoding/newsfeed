package com.newsfeed.common.config;

import com.newsfeed.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Actuator는 별도 관리 포트에만 있어야 한다. 인증 인터셉터는 /api/**만 보므로, 앱 포트에 Actuator가 있으면
 * 지표(URI 패턴, JVM, 커넥션 풀 상태 등)가 인증 없이 공개된다.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ActuatorExposureIntegrationTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void 앱_포트에서는_Actuator_엔드포인트에_접근할_수_없다() throws Exception {
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isNotFound());
        mockMvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
    }

    @Test
    void 없는_경로와_지원하지_않는_메서드는_500이_아니라_404와_405다() throws Exception {
        mockMvc.perform(get("/api/no-such-endpoint").header("X-USER-ID", 1)).andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/posts").header("X-USER-ID", 1)).andExpect(status().isMethodNotAllowed());
    }
}

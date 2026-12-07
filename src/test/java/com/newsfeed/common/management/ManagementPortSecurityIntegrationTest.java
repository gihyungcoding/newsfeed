package com.newsfeed.common.management;

import com.newsfeed.TestcontainersConfiguration;
import com.newsfeed.common.messaging.Topics;
import com.newsfeed.fanout.application.port.in.ProcessPostCreatedUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 관리 포트는 "내부망에만 연다"는 배치 약속만으로 보호되고 있었다 (docs/case-studies/17). 실제로는 모든 인터페이스에서
 * 듣고, 닿기만 하면 누구나 DLT 재처리(쓰기)를 부를 수 있었다. 역할별로 막는다.
 *
 * <ul>
 *   <li>헬스: 자격 증명 없이 — 로드밸런서·오케스트레이터가 부른다</li>
 *   <li>지표(prometheus, metrics, info): 수집기 계정(monitor) 이상</li>
 *   <li>DLT 조회·재처리: 운영자 계정(operator)만 — 조회도 메시지 본문과 예외 메시지를 보여 준다</li>
 * </ul>
 *
 * <p>설정은 {@code DeadLetterReplayIntegrationTest}와 같게 둔다 — 컨텍스트마다 컨테이너를 새로 띄우므로 컨텍스트를
 * 공유한다. 그래서 이 테스트가 쓰지 않는 스파이 빈도 같이 선언한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.server.port=0",
                "management.prometheus.metrics.export.enabled=true", // 테스트는 기본으로 내보내기를 끈다
                "newsfeed.management.auth.monitor-password={noop}test-monitor",
                "newsfeed.management.auth.operator-password={noop}test-operator"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class ManagementPortSecurityIntegrationTest {

    @LocalManagementPort
    int managementPort;
    @LocalServerPort
    int serverPort;

    /** DeadLetterReplayIntegrationTest와 컨텍스트를 공유하려고 같은 스파이를 둔다. */
    @MockitoSpyBean
    ProcessPostCreatedUseCase processPostCreatedUseCase;

    @Test
    void 자격_증명_없이는_DLT를_조회하거나_재처리할_수_없다() {
        assertThat(get("/actuator/deadletters", null)).isEqualTo(401);
        assertThat(replay(null)).isEqualTo(401);
    }

    @Test
    void 비밀번호가_틀리면_거부한다() {
        assertThat(replay(basic("operator", "wrong"))).isEqualTo(401);
    }

    @Test
    void 지표_수집기_계정은_지표만_읽고_DLT는_다룰_수_없다() {
        String monitor = basic("monitor", "test-monitor");
        assertThat(get("/actuator/prometheus", monitor)).isEqualTo(200);
        assertThat(get("/actuator/metrics", monitor)).isEqualTo(200);
        assertThat(get("/actuator/deadletters", monitor)).isEqualTo(403);
        assertThat(replay(monitor)).isEqualTo(403);
    }

    @Test
    void 자격_증명_없이는_지표도_읽을_수_없다() {
        assertThat(get("/actuator/prometheus", null)).isEqualTo(401);
        assertThat(get("/actuator/metrics", null)).isEqualTo(401);
    }

    @Test
    void 운영자_계정은_DLT를_조회하고_재처리할_수_있다() {
        String operator = basic("operator", "test-operator");
        assertThat(get("/actuator/deadletters", operator)).isEqualTo(200);
        assertThat(replay(operator)).isEqualTo(200);
    }

    @Test
    void 헬스_체크는_자격_증명_없이_열려_있고_세부_정보는_보이지_않는다() {
        String body = management().get().uri("/actuator/health/readiness").retrieve().body(String.class);
        assertThat(body).contains("\"status\":\"UP\"").doesNotContain("components");
        assertThat(get("/actuator/health/liveness", null)).isEqualTo(200);
    }

    @Test
    void 앱_포트의_API는_관리_포트_인증의_영향을_받지_않는다() {
        Integer status = RestClient.create("http://localhost:" + serverPort).post().uri("/api/users")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"username\":\"mgmt-sec-user\",\"displayName\":\"U\"}")
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(status).isEqualTo(201);
        // 앱 포트에는 관리 엔드포인트가 없다
        Integer actuatorOnAppPort = RestClient.create("http://localhost:" + serverPort).get().uri("/actuator/deadletters")
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(actuatorOnAppPort).isEqualTo(404);
    }

    private Integer get(String path, String authorization) {
        return management().get().uri(path)
                .headers(h -> {
                    if (authorization != null) {
                        h.set(HttpHeaders.AUTHORIZATION, authorization);
                    }
                })
                .exchange((req, res) -> res.getStatusCode().value());
    }

    private Integer replay(String authorization) {
        return management().post().uri("/actuator/deadletters/{topic}", Topics.POST_CREATED)
                .headers(h -> {
                    if (authorization != null) {
                        h.set(HttpHeaders.AUTHORIZATION, authorization);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON).body("{\"max\":1}")
                .exchange((req, res) -> res.getStatusCode().value());
    }

    private static String basic(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private RestClient management() {
        return RestClient.create("http://localhost:" + managementPort);
    }
}

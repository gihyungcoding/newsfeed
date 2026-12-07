package com.newsfeed.common.management;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.util.matcher.OrRequestMatcher;

import java.util.ArrayList;
import java.util.List;

/**
 * 관리 포트(Actuator) 인증 (docs/case-studies/17).
 *
 * <p>관리 포트는 "내부망에만 연다"는 배치 약속으로만 보호되고 있었다. 실제로는 모든 인터페이스에서 듣고, 같은 망의
 * 누구나 DLT 재처리(쓰기)를 부를 수 있었다. 네트워크 경계가 틀어져도 앱이 스스로 막도록 역할별 HTTP Basic 인증을 둔다.
 *
 * <ul>
 *   <li>헬스: 열어 둔다 — 로드밸런서·오케스트레이터가 부르고, 세부 정보는 내보내지 않는다(show-details 기본값 never)</li>
 *   <li>지표와 엔드포인트 목록: {@code monitor} 또는 {@code operator}</li>
 *   <li>그 밖의 모든 엔드포인트(DLT 조회·재처리 포함): {@code operator}만. 새로 노출하는 엔드포인트도 기본으로 여기에 든다</li>
 * </ul>
 *
 * <p><b>앱 포트에는 걸지 않는다.</b> 이 체인은 Actuator 엔드포인트 요청에만 맞는다. 별도 관리 포트를 쓰면
 * {@link EndpointRequest}는 관리 서버의 요청에만 맞으므로, 앱 포트의 {@code /api/**}는 어떤 체인에도 맞지 않아
 * 그대로 지나간다 — API 인증은 지금처럼 {@code AuthInterceptor}가 한다.
 *
 * <p><b>CSRF 보호를 끄는 이유.</b> 세션·쿠키를 쓰지 않는다(STATELESS). 브라우저가 기억한 Basic 자격 증명을 다른
 * 사이트가 실어 보내게 만드는 경우가 남지만, 쓰기 엔드포인트는 JSON 본문만 받는다. 폼·{@code text/plain} 요청은
 * 415로 거부되고, 다른 출처의 JSON 요청은 사전 요청(preflight)에서 막힌다(CORS를 열지 않았다).
 */
@Configuration(proxyBeanMethods = false)
class ManagementSecurityConfig {

    static final String MONITOR = "MONITOR";
    static final String OPERATOR = "OPERATOR";

    private static final Logger log = LoggerFactory.getLogger(ManagementSecurityConfig.class);

    @Bean
    SecurityFilterChain managementSecurityFilterChain(HttpSecurity http) throws Exception {
        http.securityMatcher(new OrRequestMatcher(EndpointRequest.toAnyEndpoint(), EndpointRequest.toLinks()))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(EndpointRequest.to("health")).permitAll()
                        .requestMatchers(EndpointRequest.to("prometheus", "metrics", "info"), EndpointRequest.toLinks())
                        .hasAnyRole(MONITOR, OPERATOR)
                        .anyRequest().hasRole(OPERATOR))
                .httpBasic(basic -> basic.realmName("newsfeed-management"))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .csrf(csrf -> csrf.disable());
        return http.build();
    }

    @Bean
    UserDetailsService managementUsers(ManagementAuthProperties properties) {
        List<UserDetails> users = new ArrayList<>();
        addIfConfigured(users, "monitor", properties.monitorPassword(), MONITOR);
        addIfConfigured(users, "operator", properties.operatorPassword(), OPERATOR);
        return new InMemoryUserDetailsManager(users);
    }

    private static void addIfConfigured(List<UserDetails> users, String username, String encodedPassword, String role) {
        if (encodedPassword == null || encodedPassword.isBlank()) {
            log.warn("관리 포트 계정 '{}'의 비밀번호가 없어 계정을 만들지 않았다 — 그 계정이 필요한 엔드포인트는 닫혀 있다", username);
            return;
        }
        if (!encodedPassword.startsWith("{")) {
            // 인코더 표시가 없으면 매 요청이 인증 실패한다. 평문을 실수로 넣은 것이므로 시작부터 실패시킨다.
            throw new IllegalStateException("관리 포트 계정 '" + username
                    + "'의 비밀번호는 {bcrypt}$2a$... 처럼 인코더 표시가 붙은 형식이어야 합니다");
        }
        users.add(User.withUsername(username).password(encodedPassword).roles(role).build());
    }
}

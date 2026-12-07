package com.newsfeed.common.management;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ManagementSecurityConfigTest {

    private final ManagementSecurityConfig config = new ManagementSecurityConfig();

    @Test
    void 비밀번호가_없는_계정은_만들지_않는다_그_계정이_필요한_엔드포인트는_닫힌다() {
        UserDetailsService users = config.managementUsers(new ManagementAuthProperties("{noop}m", ""));

        assertThat(users.loadUserByUsername("monitor").getAuthorities()).extracting(Object::toString)
                .containsExactly("ROLE_MONITOR");
        assertThatThrownBy(() -> users.loadUserByUsername("operator")).isInstanceOf(UsernameNotFoundException.class);
    }

    @Test
    void 인코더_표시가_없는_평문_비밀번호는_시작부터_거부한다() {
        assertThatThrownBy(() -> config.managementUsers(new ManagementAuthProperties(null, "plain-secret")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("operator");
    }
}

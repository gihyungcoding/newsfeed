package com.newsfeed.common.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class RedisGuardTest {

    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final RedisGuard guard = new RedisGuard(redisTemplate,
            new RedisGuardProperties(Duration.ofMillis(100), 2, 1000), new SimpleMeterRegistry());

    @Test
    void 장애_후_요청이_없어도_HALF_OPEN에서_갱신을_놓친_캐시를_정리한다() throws Exception {
        // 갱신 실패 2번으로 서킷이 열리고, 두 키가 정리 대기에 들어간다
        guard.update(() -> { throw new RedisConnectionFailureException("down"); }, List.of("cnt:post:1"));
        guard.update(() -> { throw new RedisConnectionFailureException("down"); }, List.of("cnt:post:2"));
        assertThat(guard.isOpen()).isTrue();
        assertThat(guard.pendingInvalidationCount()).isEqualTo(2);

        Thread.sleep(300); // 열림 유지 시간(100ms)이 지나 HALF_OPEN으로 자동 전환
        given(redisTemplate.delete(anyCollection())).willReturn(2L);

        guard.drainPendingInvalidations();

        // 시험 호출이 3번 성공해야 닫히는데, 요청이 없으면 영영 닫히지 않는다 — 그래도 정리는 끝나야 한다
        assertThat(guard.pendingInvalidationCount()).isZero();
    }

    @Test
    void 서킷이_열려_있는_동안에는_정리를_시도하지_않는다() {
        guard.update(() -> { throw new RedisConnectionFailureException("down"); }, List.of("cnt:post:1"));
        guard.update(() -> { throw new RedisConnectionFailureException("down"); }, List.of("cnt:post:2"));

        guard.drainPendingInvalidations();

        assertThat(guard.pendingInvalidationCount()).isEqualTo(2);
    }
}

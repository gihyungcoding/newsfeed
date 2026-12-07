package com.newsfeed.common.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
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
            new RedisGuardProperties(Duration.ofMillis(100), 2, 1000, Duration.ofSeconds(10)), new SimpleMeterRegistry());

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

    /** 운영 설정(application.yml)과 같은 값의 가드. 위의 가드는 정리 동작을 보려고 일부러 아주 민감하게 만든 것이다. */
    private RedisGuard productionLikeGuard() {
        return new RedisGuard(mock(StringRedisTemplate.class),
                new RedisGuardProperties(Duration.ofSeconds(5), 10, 100_000, Duration.ofSeconds(2)), new SimpleMeterRegistry());
    }

    @Test
    void 정상_호출_사이에_몰린_짧은_실패에는_서킷이_열리지_않는다() {
        RedisGuard production = productionLikeGuard();
        // 초당 수천 건을 처리하는 중에 Redis(또는 앱)가 0.3초 멈추면, 그 순간 진행 중이던 호출 10여 건이 함께 타임아웃난다
        for (int i = 0; i < 2_000; i++) {
            production.read(() -> "ok", "fallback");
        }
        for (int i = 0; i < 10; i++) {
            production.read(() -> { throw new QueryTimeoutException("Command timed out after 300 millisecond(s)"); }, "fallback");
        }

        assertThat(production.isOpen()).as("순간 정지를 Redis 장애로 오판하면 5초간 모든 조회가 DB 대체 경로(503)로 간다").isFalse();
    }

    @Test
    void 실패가_계속되면_서킷이_열린다() {
        RedisGuard production = productionLikeGuard();
        for (int i = 0; i < 2_000; i++) {
            production.read(() -> "ok", "fallback");
        }
        for (int i = 0; i < 3_000; i++) {
            production.read(() -> { throw new RedisConnectionFailureException("down"); }, "fallback");
        }

        assertThat(production.isOpen()).isTrue();
    }
}

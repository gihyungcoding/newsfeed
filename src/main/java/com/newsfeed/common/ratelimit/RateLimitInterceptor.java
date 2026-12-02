package com.newsfeed.common.ratelimit;

import com.newsfeed.common.auth.AuthInterceptor;
import com.newsfeed.common.cache.RedisGuard;
import com.newsfeed.common.cache.RedisKeys;
import com.newsfeed.common.error.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.Duration;

/**
 * API 진입 계층의 처리율 제한. Redis 카운터 기반 고정 윈도(fixed window) 방식.
 * 사용자별로 초 단위 윈도 키를 만들어 INCR하고, 한도를 넘으면 429를 반환한다.
 *
 * <p>고정 윈도는 윈도 경계에서 순간적으로 한도의 2배까지 허용될 수 있는 단순한 방식이다.
 * 정밀한 제어가 필요해지면 토큰 버킷이나 슬라이딩 윈도로 교체한다.
 *
 * <p>Redis를 쓸 수 없으면 제한 없이 통과시킨다(fail-open). 처리율 제한은 보조 장치라서, 이 때문에 모든
 * API를 막는 것(fail-closed)이 더 큰 피해다. 장애 중 남용은 비싼 경로(피드 DB 대체 조회)의 동시 실행
 * 상한이 막는다 (docs/case-studies/07).
 */
@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final StringRedisTemplate redisTemplate;
    private final RedisGuard guard;
    private final RateLimitProperties properties;

    public RateLimitInterceptor(StringRedisTemplate redisTemplate, RedisGuard guard, RateLimitProperties properties) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Object userId = request.getAttribute(AuthInterceptor.USER_ID_ATTRIBUTE);
        if (userId == null) {
            return true; // 비인증(공개) 요청은 제한하지 않는다
        }
        long window = System.currentTimeMillis() / 1000;
        String key = RedisKeys.rateLimit((Long) userId, window);
        Long count = guard.read(() -> {
            Long c = redisTemplate.opsForValue().increment(key);
            if (c != null && c == 1) {
                // 윈도가 지나면 키가 자연 소멸하도록 여유를 둔 TTL
                redisTemplate.expire(key, Duration.ofSeconds(2));
            }
            return c;
        }, null); // null = 판단 불가 → 통과
        if (count != null && count > properties.requestsPerSecond()) {
            throw ApiException.tooManyRequests("RATE_LIMIT_EXCEEDED",
                    "초당 요청 한도(%d)를 초과했습니다".formatted(properties.requestsPerSecond()));
        }
        return true;
    }
}

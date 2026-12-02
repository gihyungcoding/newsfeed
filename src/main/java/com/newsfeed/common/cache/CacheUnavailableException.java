package com.newsfeed.common.cache;

/**
 * Redis를 지금 쓸 수 없다(연결 실패, 타임아웃, 서킷 열림). 캐시를 "없어도 되는" 곳은 {@link RedisGuard}가
 * 이 예외를 흡수하고, 캐시가 유일한 원천이거나(피드 push분) 반드시 써야 하는(팬아웃) 곳만 이 예외를 받아
 * 각자의 대체 경로로 처리한다.
 */
public class CacheUnavailableException extends RuntimeException {

    public CacheUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}

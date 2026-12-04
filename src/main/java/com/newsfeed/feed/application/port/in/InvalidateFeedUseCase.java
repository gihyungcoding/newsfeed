package com.newsfeed.feed.application.port.in;

/** 팔로우 관계가 바뀐 사용자의 피드 캐시를 무효화한다. 다음 조회가 새 관계로 재구성한다. 여러 번 불러도 같다. */
public interface InvalidateFeedUseCase {

    void invalidate(long userId);
}

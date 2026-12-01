package com.newsfeed.user.application.port.in;

import java.util.List;

/** followerId가 팔로우하는 사용자 ID 목록. feed 컨텍스트가 피드 캐시를 DB에서 재구성할 때 쓴다. */
public interface GetFollowingIdsUseCase {

    List<Long> followingIds(long followerId);
}

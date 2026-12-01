package com.newsfeed.engagement.application.port.out;

/**
 * 좋아요한 사용자 캐시 (post-likers:{postId}, Redis Set). 캐시 분류상 멤버십.
 *
 * <p>{@code exists}와 {@code isMember}를 분리한 이유: Redis Set이 비어 있는 것과 캐시 키
 * 자체가 없는 것(TTL 만료 등 콜드 상태)을 구분해야 한다. 후자일 때만 DB로 fallback해야
 * "그 포스트를 아무도 안 좋아함"과 "캐시가 아직 안 채워짐"을 혼동하지 않는다.
 */
public interface PostLikersCachePort {

    /**
     * 캐시 키가 있을 때만 추가한다. 만료된 뒤의 좋아요가 원소 1개짜리 Set을 새로 만들면,
     * {@link #exists}가 true가 되어 그 전에 좋아요한 사용자들이 isMember=false로 판정된다.
     */
    void addIfPresent(long postId, long userId);

    void remove(long postId, long userId);

    /** 캐시 키(Set) 자체가 존재하는지 — false면 콜드 상태이니 호출자가 DB로 판정해야 한다. */
    boolean exists(long postId);

    /** exists(postId)가 true일 때만 신뢰할 수 있는 결과다. */
    boolean isMember(long postId, long userId);
}

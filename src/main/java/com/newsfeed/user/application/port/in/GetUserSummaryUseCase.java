package com.newsfeed.user.application.port.in;

import java.util.Collection;
import java.util.Map;

/**
 * 다른 컨텍스트(feed)가 피드 아이템의 작성자 정보를 조립할 때 쓰는 좁은 유스케이스.
 *
 * <p>반환 타입이 도메인 객체 {@code User}가 아니라 이 인터페이스 안에 정의된 {@link UserSummary}인
 * 이유는 {@link GetFollowCountsUseCase}와 같다 — port.in의 반환 타입은 다른 컨텍스트가 그대로
 * 받아 쓰는 공개 계약이므로, 도메인 객체를 그대로 반환하면 컨텍스트 경계가 새어 나간다.
 */
public interface GetUserSummaryUseCase {

    UserSummary getSummary(long userId);

    /**
     * 여러 사용자의 요약을 한 번에 조회한다 (피드 한 페이지의 작성자들). 존재하지 않는 id는 결과에서
     * 빠진다 — 단건 조회처럼 404로 실패시키면 탈퇴한 작성자 한 명 때문에 피드 전체가 깨진다.
     */
    Map<Long, UserSummary> getSummaries(Collection<Long> userIds);

    record UserSummary(long id, String username, String displayName) {
    }
}

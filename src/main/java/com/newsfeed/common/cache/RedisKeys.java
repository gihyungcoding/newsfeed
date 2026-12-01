package com.newsfeed.common.cache;

/**
 * 모든 Redis 키 패턴을 한곳에 모은다 (docs/03-detailed-design.md §3.2 캐시 카탈로그).
 * 어댑터마다 키 문자열을 하드코딩하면 오타 버그와 "이 키를 누가 쓰는지" 추적 불가 문제가
 * 생기므로, 키 조립은 항상 이 클래스를 거치도록 강제한다.
 */
public final class RedisKeys {

    private RedisKeys() {
    }

    // 시간순 인덱스(Sorted Set) 키들은 v2: 멤버를 SortableMember(19자리 0 채움)로 바꾸면서 저장 포맷이
    // 달라졌다. 같은 키에 옛 포맷("10")과 새 포맷("000...10")이 섞이면 같은 글이 두 번 들어가므로 키를
    // 분리한다. 옛 키는 TTL로 자연 소멸하고, 새 키는 조회 시 콜드 스타트 재구성으로 채워진다.

    /** 뉴스피드 캐시 (Sorted Set, member=SortableMember(postId), score=작성시각). */
    public static String feed(long userId) {
        return "feed:v2:" + userId;
    }

    /** 사용자 프로필 캐시 (Hash). */
    public static String userProfile(long userId) {
        return "user:" + userId;
    }

    /** 팔로워/팔로잉 횟수 캐시 (Hash {followers, following}). */
    public static String userCounts(long userId) {
        return "cnt:user:" + userId;
    }

    /** 팔로잉 목록 캐시 (Set). */
    public static String following(long userId) {
        return "following:" + userId;
    }

    /** 포스트 콘텐츠 캐시 (Hash {authorId, content, createdAt}). */
    public static String post(long postId) {
        return "post:" + postId;
    }

    /** celebrity 최근 포스트 목록 (Sorted Set) — fanout-on-read pull 경로용. */
    public static String authorPosts(long authorId) {
        return "author-posts:v2:" + authorId;
    }

    /** 좋아요 누른 사용자 목록 (Set). */
    public static String postLikers(long postId) {
        return "post-likers:" + postId;
    }

    /** 답글 ID 목록 (Sorted Set). */
    public static String postReplies(long postId) {
        return "post-replies:v2:" + postId;
    }

    /** 좋아요/답글 횟수 캐시 (Hash {likes, replies}). */
    public static String postCounts(long postId) {
        return "cnt:post:" + postId;
    }

    /** 처리율 제한 고정 윈도 카운터 (String). */
    public static String rateLimit(long userId, long windowEpochSeconds) {
        return "ratelimit:%d:%d".formatted(userId, windowEpochSeconds);
    }
}

package com.newsfeed.user.adapter.out.kafka;

/** follow-changed 토픽의 JSON 계약. following=false면 언팔로우. */
record FollowChangedMessage(long followerId, long followeeId, boolean following) {
}

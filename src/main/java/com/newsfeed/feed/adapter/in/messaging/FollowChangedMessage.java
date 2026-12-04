package com.newsfeed.feed.adapter.in.messaging;

/** follow-changed의 소비 측 계약 — 발행 측과 클래스를 공유하지 않는다. */
record FollowChangedMessage(long followerId, long followeeId, boolean following) {
}

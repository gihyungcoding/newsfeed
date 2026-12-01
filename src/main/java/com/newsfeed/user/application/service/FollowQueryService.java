package com.newsfeed.user.application.service;

import com.newsfeed.user.application.port.in.GetCelebrityFolloweesUseCase;
import com.newsfeed.user.application.port.in.GetFollowerIdsUseCase;
import com.newsfeed.user.application.port.in.GetFollowingIdsUseCase;
import com.newsfeed.user.application.port.out.CelebrityFolloweesCachePort;
import com.newsfeed.user.application.port.out.FollowRepositoryPort;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class FollowQueryService implements GetFollowerIdsUseCase, GetCelebrityFolloweesUseCase, GetFollowingIdsUseCase {

    private final FollowRepositoryPort followRepository;
    private final CelebrityFolloweesCachePort celebrityFolloweesCache;

    public FollowQueryService(FollowRepositoryPort followRepository, CelebrityFolloweesCachePort celebrityFolloweesCache) {
        this.followRepository = followRepository;
        this.celebrityFolloweesCache = celebrityFolloweesCache;
    }

    @Override
    public List<Long> page(long followeeId, Long afterFollowerId, int limit) {
        return followRepository.findFollowerIds(followeeId, afterFollowerId, limit);
    }

    @Override
    public List<Long> followingIds(long followerId) {
        return followRepository.findFollowingIds(followerId);
    }

    @Override
    public List<Long> celebrityFolloweeIds(long followerId, int celebrityThreshold) {
        // 피드 조회마다 불리는 경로라 조인 결과를 캐싱한다. 팔로잉 수에 비례해 행을 읽는(팔로잉 102명 →
        // 약 200행) 조인이 피크 피드 QPS만큼 DB로 가지 않게 한다 (docs/case-studies/04)
        return celebrityFolloweesCache.find(followerId, celebrityThreshold).orElseGet(() -> {
            List<Long> loaded = followRepository.findCelebrityFolloweeIds(followerId, celebrityThreshold);
            celebrityFolloweesCache.save(followerId, celebrityThreshold, loaded);
            return loaded;
        });
    }
}

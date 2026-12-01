package com.newsfeed.engagement.application.service;

import com.newsfeed.engagement.application.port.in.GetLikedPostIdsUseCase;
import com.newsfeed.engagement.application.port.out.LikeRepositoryPort;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

/**
 * likedByMe 판정은 캐시 없이 DB 쿼리 하나로 한다.
 *
 * <p>예전에는 post-likers:{postId} Set 캐시를 두고 키가 없으면 DB로 fallback했다. 그런데 이 질문은
 * "이 사용자가 이 포스트들 중 무엇을 좋아했나"이고, 대부분의 답은 "아니오"다. Redis에는 빈 Set이
 * 존재할 수 없어서 좋아요가 0개인 포스트는 캐시 키가 영영 생기지 않고, 매번 DB로 fallback했다
 * (부하 테스트에서 피드 1회당 DB 조회 약 20번). PK 점 조회를 IN 하나로 묶는 편이 더 싸고 단순하다.
 */
@Service
public class GetLikedPostIdsService implements GetLikedPostIdsUseCase {

    private final LikeRepositoryPort likeRepository;

    public GetLikedPostIdsService(LikeRepositoryPort likeRepository) {
        this.likeRepository = likeRepository;
    }

    @Override
    public Set<Long> likedPostIds(List<Long> postIds, long userId) {
        if (postIds.isEmpty()) {
            return Set.of();
        }
        return likeRepository.findLikedPostIds(userId, postIds);
    }
}

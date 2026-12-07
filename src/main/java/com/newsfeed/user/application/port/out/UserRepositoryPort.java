package com.newsfeed.user.application.port.out;

import com.newsfeed.user.domain.FollowCounts;
import com.newsfeed.user.domain.User;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** 사용자 영속성 아웃바운드 포트. JPA 어댑터가 구현한다. */
public interface UserRepositoryPort {

    User save(User user);

    Optional<User> findById(long userId);

    List<User> findAllByIds(Collection<Long> userIds);

    boolean existsById(long userId);

    /**
     * 두 사용자 행을 id 오름차순으로 배타 잠금(SELECT ... FOR UPDATE)하고, 존재하는 id를 돌려준다.
     * 팔로우 관계를 바꾸는 트랜잭션은 다른 어떤 쓰기보다 먼저 이것을 부른다 (docs/case-studies/15).
     */
    List<Long> lockInIdOrder(long userIdA, long userIdB);

    boolean existsByUsername(String username);

    Optional<FollowCounts> findCounts(long userId);

    /** users.follower_count를 원자적으로 증감한다 (UPDATE ... SET x = x + delta). */
    void incrementFollowerCount(long userId, int delta);

    void incrementFollowingCount(long userId, int delta);
}

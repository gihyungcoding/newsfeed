package com.newsfeed.user.adapter.out.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

interface UserJpaRepository extends JpaRepository<UserJpaEntity, Long> {

    boolean existsByUsername(String username);

    // ORDER BY id로 InnoDB가 행을 id 순서대로 잠근다 — 반대 순서로 잠그는 트랜잭션이 없게 하는 것이 목적이다
    @Query(value = "SELECT id FROM users WHERE id IN (:ids) ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Long> lockInIdOrder(@Param("ids") Collection<Long> ids);

    @Modifying
    @Query("update UserJpaEntity u set u.followerCount = u.followerCount + :delta where u.id = :userId")
    int incrementFollowerCount(@Param("userId") long userId, @Param("delta") int delta);

    @Modifying
    @Query("update UserJpaEntity u set u.followingCount = u.followingCount + :delta where u.id = :userId")
    int incrementFollowingCount(@Param("userId") long userId, @Param("delta") int delta);
}

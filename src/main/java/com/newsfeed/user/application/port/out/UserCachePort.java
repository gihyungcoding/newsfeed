package com.newsfeed.user.application.port.out;

import com.newsfeed.user.domain.User;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 사용자 식별 정보 캐시 (user:{id}, look-aside). 콘텐츠 조립 시 작성자 정보로 재사용된다. */
public interface UserCachePort {

    Optional<User> find(long userId);

    /** 캐시에 있는 것만 담아 반환한다 — 없는 id는 결과 Map에 없다. 한 번의 왕복으로 읽는다. */
    Map<Long, User> findAll(Collection<Long> userIds);

    void save(User user);

    void saveAll(List<User> users);
}

package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.User;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByUsername(String username);

    // 用量看板只需用户标识和展示名，按 ID 固定每日榜单的同分顺序。
    List<UserName> findAllByOrderByIdAsc();

    List<UserName> findNamesByIdIn(Collection<Long> ids);

    record UserName(Long id, String username) {
    }
}

package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.User;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByUsername(String username);

    // 当日消费流水尚不存在时也需要稳定的行来串行化同一用户的入账。
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<User> findForUpdateById(Long id);

    @Query("select u.id from User u where u.id in :ids and u.role = :role")
    List<Long> findIdsByIdInAndRole(Collection<Long> ids, User.Role role);

    // 任何已分配关系（含停用角色）都阻止默认授权，不能只排除已有默认角色的用户。
    @Query("""
            select u.id from User u
            where u.role = :role
              and not exists (select 1 from UserBusinessRole r where r.userId = u.id)
            order by u.id
            """)
    List<Long> findIdsWithoutBusinessRole(User.Role role);

    // 用量看板只需用户标识和展示名，按 ID 固定每日榜单的同分顺序。
    List<UserName> findAllByOrderByIdAsc();

    List<UserName> findNamesByIdIn(Collection<Long> ids);

    record UserName(Long id, String username) {
    }
}

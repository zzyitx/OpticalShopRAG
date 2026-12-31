package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserBusinessRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface UserBusinessRoleRepository extends JpaRepository<UserBusinessRole, Long> {

    void deleteByUserId(Long userId);

    // 写入时再核对身份和全部角色关系，跳过候选查询后已由管理员授权的用户。
    @Modifying
    @Query("""
            insert into UserBusinessRole (userId, roleId)
            select u.id, :roleId from User u
            left join UserBusinessRole r on r.userId = u.id
            where u.id in :ids and u.role = :role and r.id is null
            """)
    void assignIfUnassigned(List<Long> ids, User.Role role, Long roleId);

    @Query("select ubr.roleId from UserBusinessRole ubr where ubr.userId = :userId")
    List<Long> findRoleIdsByUserId(@Param("userId") Long userId);
}

package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.BusinessRole;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface BusinessRoleRepository extends JpaRepository<BusinessRole, Long> {
    Optional<BusinessRole> findByCode(String code);

    // 并发首次启动由唯一键决定创建者，已有角色的名称、启用状态和系统标记均保留。
    @Modifying
    @Query("""
            insert into BusinessRole (code, name, systemRole, active)
            values (:code, :name, true, true) on conflict (code) do update set id = id
            """)
    void ensureSystemRole(String code, String name);
}

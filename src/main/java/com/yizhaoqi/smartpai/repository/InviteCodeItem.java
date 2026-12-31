package com.yizhaoqi.smartpai.repository;

import org.springframework.data.annotation.PersistenceCreator;

import java.time.LocalDateTime;

/** 邀请码分页只读投影，创建人仅返回标识和用户名。 */
public record InviteCodeItem(Long id, String code, Integer maxUses, Integer usedCount, LocalDateTime expiresAt,
                      Boolean enabled, UserRepository.UserName createdBy, LocalDateTime createdAt,
                      LocalDateTime updatedAt) {
    // 两个分页查询只取创建者 ID 和用户名，返回时保持原有的 createdBy 对象结构。
    @PersistenceCreator
    public InviteCodeItem(Long id, String code, Integer maxUses, Integer usedCount, LocalDateTime expiresAt,
                          Boolean enabled, Long createdById, String createdByUsername, LocalDateTime createdAt,
                          LocalDateTime updatedAt) {
        this(id, code, maxUses, usedCount, expiresAt, enabled,
                new UserRepository.UserName(createdById, createdByUsername), createdAt, updatedAt);
    }
}

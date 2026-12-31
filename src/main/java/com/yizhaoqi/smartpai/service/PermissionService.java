package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserPermissionOverride;
import com.yizhaoqi.smartpai.repository.RolePermissionRepository;
import com.yizhaoqi.smartpai.repository.UserBusinessRoleRepository;
import com.yizhaoqi.smartpai.repository.UserPermissionOverrideRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Service
public class PermissionService {

    public static final String ALL_PERMISSIONS = "*";
    public static final Set<String> DEFAULT_USER_PERMISSIONS = Set.of(
            "rag.chat.use",
            "rag.knowledge-base.view",
            "rag.knowledge-base.upload"
    );

    private final UserBusinessRoleRepository userBusinessRoleRepository;
    private final RolePermissionRepository rolePermissionRepository;
    private final UserPermissionOverrideRepository userPermissionOverrideRepository;

    public PermissionService(UserBusinessRoleRepository userBusinessRoleRepository,
                             RolePermissionRepository rolePermissionRepository,
                             UserPermissionOverrideRepository userPermissionOverrideRepository) {
        this.userBusinessRoleRepository = userBusinessRoleRepository;
        this.rolePermissionRepository = rolePermissionRepository;
        this.userPermissionOverrideRepository = userPermissionOverrideRepository;
    }

    @Transactional(readOnly = true)
    public Set<String> getEffectivePermissions(User user) {
        if (user.getRole() == User.Role.ADMIN) {
            return Set.of(ALL_PERMISSIONS);
        }

        var roleIds = userBusinessRoleRepository.findRoleIdsByUserId(user.getId());
        var base = resolveRolePermissions(roleIds);
        return applyOverrides(base, userPermissionOverrideRepository.findByUserId(user.getId()));
    }

    /** 详情展示和权限计算共用本次读取的角色与覆盖。管理员也要展示分配记录。 */
    @Transactional(readOnly = true)
    public PermissionDetails getPermissionDetails(User user) {
        var roleIds = userBusinessRoleRepository.findRoleIdsByUserId(user.getId());
        var overrides = userPermissionOverrideRepository.findByUserId(user.getId());
        var effective = user.getRole() == User.Role.ADMIN
                ? Set.of(ALL_PERMISSIONS)
                : applyOverrides(resolveRolePermissions(roleIds), overrides);
        return new PermissionDetails(roleIds, overrides, effective);
    }

    private Collection<String> resolveRolePermissions(List<Long> roleIds) {
        // 只有未分配业务角色的用户沿用默认权限，已分配的空角色不补授权。
        return roleIds.isEmpty()
                ? DEFAULT_USER_PERMISSIONS
                : rolePermissionRepository.findPermissionCodesByRoleIds(roleIds);
    }

    private Set<String> applyOverrides(Collection<String> base, List<UserPermissionOverride> overrides) {
        Set<String> effective = new LinkedHashSet<>(base);
        Set<String> denied = new LinkedHashSet<>();
        for (UserPermissionOverride override : overrides) {
            if (override.getEffect() == UserPermissionOverride.Effect.DENY) {
                denied.add(override.getPermissionCode());
            } else {
                effective.add(override.getPermissionCode());
            }
        }
        // 拒绝优先于角色和个人授予，不依赖覆盖记录的返回顺序。
        effective.removeAll(denied);
        return Set.copyOf(effective);
    }

    @Transactional(readOnly = true)
    public boolean hasPermission(User user, String permissionCode) {
        return user.getRole() == User.Role.ADMIN || getEffectivePermissions(user).contains(permissionCode);
    }

    public record PermissionDetails(List<Long> roleIds, List<UserPermissionOverride> overrides,
                                    Set<String> effectivePermissions) {
    }
}

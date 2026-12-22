package com.yizhaoqi.smartpai.security;

import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.PermissionService;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

@Component("permissionAuthorization")
public class PermissionAuthorization {

    private final UserRepository userRepository;
    private final PermissionService permissionService;

    public PermissionAuthorization(UserRepository userRepository, PermissionService permissionService) {
        this.userRepository = userRepository;
        this.permissionService = permissionService;
    }

    public boolean has(Authentication authentication, String permissionCode) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        User user = userRepository.findByUsername(authentication.getName()).orElse(null);
        return user != null && permissionService.hasPermission(user, permissionCode);
    }

    /**
     * 聊天工作线程持有 WebSocket 已认证用户的主键，按当前角色及个人覆盖重新判权。
     */
    public boolean hasForUserId(String userId, String permissionCode) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        long parsedUserId;
        try {
            parsedUserId = Long.parseLong(userId);
        } catch (NumberFormatException exception) {
            return false;
        }
        User user = userRepository.findById(parsedUserId).orElse(null);
        if (user == null) {
            return false;
        }
        return permissionService.hasPermission(user, permissionCode);
    }
}

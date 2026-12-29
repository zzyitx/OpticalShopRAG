package com.yizhaoqi.smartpai.config;

import com.yizhaoqi.smartpai.security.InternalOcrAuthorizationManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 配置Spring Security的类
 * 该类定义了应用的安全配置，包括请求的授权规则、CSRF保护的配置以及会话管理策略
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {

    private static final Logger logger = LoggerFactory.getLogger(SecurityConfig.class);

    @Autowired
    private JwtAuthenticationFilter jwtAuthenticationFilter;
    
    @Autowired
    private OrgTagAuthorizationFilter orgTagAuthorizationFilter;

    @Autowired
    private InternalOcrAuthorizationManager internalOcrAuthorizationManager;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        try {
            http.csrf(csrf -> csrf.disable())
                    .authorizeHttpRequests(authorize -> authorize
                            // 允许静态资源访问
                            .requestMatchers("/", "/test.html", "/static/test.html", "/static/**", "/*.js", "/*.css", "/*.ico").permitAll()
                            // 允许 WebSocket 连接
                            .requestMatchers("/chat/**", "/ws/**").permitAll()
                            // 允许登录注册接口
                            .requestMatchers("/api/v1/users/register", "/api/v1/users/login").permitAll()
                            // 微信通知没有用户登录态，只有该 POST 由支付 SDK 验签后才可结算。
                            .requestMatchers(HttpMethod.POST, "/api/v1/recharge/pay-callback").permitAll()
                            // 允许测试接口
                            .requestMatchers("/api/v1/test/**").permitAll()
                            // 内部 OCR 回调先限制为真实 loopback 对端，业务层再校验 callback token
                            .requestMatchers("/api/v1/internal/ocr/**").access(internalOcrAuthorizationManager)
                            // 文件上传和下载相关接口 - 普通用户和管理员都可访问
                            .requestMatchers(
                                    "/api/v1/upload/**",
                                    "/api/v1/parse",
                                    "/api/v1/documents/download",
                                    "/api/v1/documents/preview",
                                    "/api/v1/documents/page-preview"
                            ).hasAnyRole("USER", "ADMIN")
                            // 对话历史相关接口 - 用户只能查看自己的历史，管理员可以查看所有
                            .requestMatchers("/api/v1/users/conversation/**").hasAnyRole("USER", "ADMIN")
                            // 搜索接口 - 普通用户和管理员都可访问
                            .requestMatchers("/api/search/**").hasAnyRole("USER", "ADMIN")
                            // 聊天相关接口 - WebSocket停止Token获取
                            .requestMatchers("/api/v1/chat/**").hasAnyRole("USER", "ADMIN")
                            // 管理员专属接口 - 知识库管理、系统状态、用户活动监控
                            .requestMatchers("/api/v1/admin/**").hasRole("ADMIN")
                            // 用户组织标签管理接口
                            .requestMatchers("/api/v1/users/primary-org").hasAnyRole("USER", "ADMIN")
                            // 其他请求需要认证
                            .anyRequest().authenticated())
                    // 设置会话创建策略为STATELESS，表示不会创建会话，通常用于无状态的API应用
                    .sessionManagement(session -> session
                            .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                    .addFilterAfter(orgTagAuthorizationFilter, JwtAuthenticationFilter.class);

            logger.info("Security configuration loaded successfully.");
            return http.build();
        } catch (Exception e) {
            logger.error("Failed to configure security filter chain", e);
            throw e;
        }
    }
}

package com.yizhaoqi.smartpai.utils;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * 请求工具类
 *
 * @author YiHui
 * @date 2026/03/18
 */
public class HttpRequestUtil {
    private static final int MAX_NOTIFICATION_BYTES = 1024 * 1024;

    /** 支付通知按 UTF-8 原文验签，保留换行并限制匿名请求的内存占用。 */
    public static String readReqData(HttpServletRequest request) {
        try (var input = request.getInputStream()) {
            byte[] body = input.readNBytes(MAX_NOTIFICATION_BYTES + 1);
            if (body.length > MAX_NOTIFICATION_BYTES) {
                throw new IllegalArgumentException("支付通知内容过大");
            }
            return new String(body, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }


    public static String getClientIp() {
        // 从上下文中获取 HttpServletRequest
        HttpServletRequest request = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        return resolveClientIp(request);
    }

    public static String resolveClientIp(HttpServletRequest request) {
        return firstUsableIp(
                request.getHeader("CF-Connecting-IP"),
                request.getHeader("True-Client-IP"),
                extractForwardedForIp(request.getHeader("X-Forwarded-For")),
                request.getHeader("X-Real-IP"),
                request.getHeader("Proxy-Client-IP"),
                request.getHeader("WL-Proxy-Client-IP"),
                request.getRemoteAddr()
        ).orElse("unknown");
    }

    private static Optional<String> firstUsableIp(String... candidates) {
        return Arrays.stream(candidates)
                .filter(HttpRequestUtil::isUsableIp)
                .findFirst();
    }

    private static boolean isUsableIp(String ip) {
        return ip != null && !ip.isBlank() && !"unknown".equalsIgnoreCase(ip);
    }

    private static String extractForwardedForIp(String xForwardedFor) {
        if (xForwardedFor == null || xForwardedFor.isBlank()) {
            return null;
        }
        return Arrays.stream(xForwardedFor.split(","))
                .map(String::trim)
                .filter(HttpRequestUtil::isUsableIp)
                .findFirst()
                .orElse(null);
    }
}

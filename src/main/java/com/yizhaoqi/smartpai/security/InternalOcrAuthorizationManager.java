package com.yizhaoqi.smartpai.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.function.Supplier;

/**
 * 仅允许由本机进程调用内部 OCR 接口。
 */
@Component
public class InternalOcrAuthorizationManager implements AuthorizationManager<RequestAuthorizationContext> {

    private final IpAddressMatcher ipv4Loopback = new IpAddressMatcher("127.0.0.0/8");
    private final IpAddressMatcher ipv6Loopback = new IpAddressMatcher("::1");

    @Override
    public AuthorizationDecision check(Supplier<Authentication> authentication,
                                       RequestAuthorizationContext context) {
        if (context == null || context.getRequest() == null) {
            return new AuthorizationDecision(false);
        }

        HttpServletRequest request = context.getRequest();
        String remoteAddress = request.getRemoteAddr();
        if (!StringUtils.hasText(remoteAddress)) {
            return new AuthorizationDecision(false);
        }

        boolean ipv4Literal = remoteAddress.matches("[0-9.]+");
        boolean ipv6Literal = remoteAddress.indexOf(':') >= 0
                && remoteAddress.matches("[0-9a-fA-F:.]+");
        if (!ipv4Literal && !ipv6Literal) {
            return new AuthorizationDecision(false);
        }

        try {
            // 只信任容器提供的真实对端地址，不读取可由客户端伪造的转发头。
            return new AuthorizationDecision(
                    ipv4Loopback.matches(remoteAddress) || ipv6Loopback.matches(remoteAddress));
        } catch (IllegalArgumentException exception) {
            // 非法地址必须安全拒绝，不能让解析异常转化为绕过授权。
            return new AuthorizationDecision(false);
        }
    }
}

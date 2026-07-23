package com.yizhaoqi.smartpai.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalOcrAuthorizationManagerTest {

    private final InternalOcrAuthorizationManager authorizationManager =
            new InternalOcrAuthorizationManager();

    @Test
    void allowsIpv4LoopbackRange() {
        assertTrue(check("127.0.0.1"));
        assertTrue(check("127.42.3.9"));
    }

    @Test
    void allowsIpv6Loopback() {
        assertTrue(check("::1"));
    }

    @Test
    void rejectsPublicAndPrivateNetworkAddresses() {
        assertFalse(check("203.0.113.10"));
        assertFalse(check("192.168.1.20"));
        assertFalse(check("10.0.0.8"));
    }

    @Test
    void ignoresSpoofableForwardedForHeader() {
        MockHttpServletRequest request = request("203.0.113.10");
        request.addHeader("X-Forwarded-For", "127.0.0.1");

        assertFalse(check(request));
    }

    @Test
    void rejectsMissingOrMalformedRemoteAddressWithoutThrowing() {
        assertFalse(check((String) null));
        assertFalse(check("localhost"));
        assertFalse(check("not-an-ip-address"));
    }

    private boolean check(String remoteAddress) {
        return check(request(remoteAddress));
    }

    private boolean check(MockHttpServletRequest request) {
        AuthorizationDecision decision = authorizationManager.check(
                () -> null,
                new RequestAuthorizationContext(request));
        return decision != null && decision.isGranted();
    }

    private MockHttpServletRequest request(String remoteAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddress);
        return request;
    }
}

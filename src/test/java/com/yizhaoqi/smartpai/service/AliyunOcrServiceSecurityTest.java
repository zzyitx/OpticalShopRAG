package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AliyunOcrServiceSecurityTest {

    @Test
    void disabledOcrCanStartAndDoesNotRequireCallbackToken() {
        AliyunOcrService service = service(false, "   ");

        assertFalse(service.isCallbackTokenRequired());
        assertDoesNotThrow(() -> service.verifyCallbackToken(null));
        assertDoesNotThrow(() -> service.verifyCallbackToken("unexpected-token"));

        AliyunOcrService disabledWithRetainedSecret = service(false, "retained-callback-token");
        assertFalse(disabledWithRetainedSecret.isCallbackTokenRequired());
        assertDoesNotThrow(() -> disabledWithRetainedSecret.verifyCallbackToken(null));
    }

    @Test
    void enabledOcrFailsFastWhenCallbackTokenIsMissing() {
        for (String missingToken : new String[]{null, "", "  "}) {
            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service(true, missingToken));

            assertTrue(exception.getMessage().contains("callback token"));
            assertFalse(exception.getMessage().contains("access-key-id"));
            assertFalse(exception.getMessage().contains("access-key-secret"));
        }
    }

    @Test
    void enabledOcrRejectsMissingOrIncorrectCallbackToken() {
        AliyunOcrService service = service(true, "expected-callback-token");

        ResponseStatusException missing = assertThrows(
                ResponseStatusException.class,
                () -> service.verifyCallbackToken(null));
        ResponseStatusException incorrect = assertThrows(
                ResponseStatusException.class,
                () -> service.verifyCallbackToken("wrong-callback-token"));

        assertEquals(HttpStatus.UNAUTHORIZED, missing.getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, incorrect.getStatusCode());
    }

    @Test
    void enabledOcrAcceptsExactCallbackToken() {
        AliyunOcrService service = service(true, "expected-callback-token");

        assertTrue(service.isCallbackTokenRequired());
        assertDoesNotThrow(() -> service.verifyCallbackToken("expected-callback-token"));
    }

    private AliyunOcrService service(boolean enabled, String callbackToken) {
        return new AliyunOcrService(
                new ObjectMapper(),
                enabled,
                "ocr-api.cn-hangzhou.aliyuncs.com",
                "access-key-id",
                "access-key-secret",
                "Advanced",
                "points",
                true,
                false,
                false,
                false,
                10_000,
                60_000,
                callbackToken);
    }
}

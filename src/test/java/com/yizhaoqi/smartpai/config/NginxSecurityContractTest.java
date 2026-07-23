package com.yizhaoqi.smartpai.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NginxSecurityContractTest {

    private static final Path NGINX_CONFIG = Path.of("docs", "nginx.conf");
    private static final String MATRIX_PARAMETER_OCR_PATTERN =
            "^/api(?:;[^/]*)?/v1(?:;[^/]*)?/internal(?:;[^/]*)?/ocr(?:;[^/]*)?(?:/|$)";

    @Test
    void blocksExactAndNestedInternalOcrPathsBeforeApiProxy() throws IOException {
        String config = Files.readString(NGINX_CONFIG, StandardCharsets.UTF_8);
        String exactBlock = locationBlock(config, "location\\s*=\\s*/api/v1/internal/ocr");
        String nestedBlock = locationBlock(config, "location\\s*\\^~\\s*/api/v1/internal/ocr/");
        int genericApiLocation = config.indexOf("location /api/");

        assertTrue(exactBlock.matches("(?s).*return\\s+(403|404);.*"));
        assertTrue(nestedBlock.matches("(?s).*return\\s+(403|404);.*"));
        assertFalse(exactBlock.contains("proxy_pass"));
        assertFalse(nestedBlock.contains("proxy_pass"));
        assertTrue(config.indexOf("location = /api/v1/internal/ocr") < genericApiLocation);
        assertTrue(config.indexOf("location ^~ /api/v1/internal/ocr/") < genericApiLocation);
    }

    @Test
    void keepsOrdinaryApiRequestsProxiedToBackend() throws IOException {
        String config = Files.readString(NGINX_CONFIG, StandardCharsets.UTF_8);
        String apiBlock = locationBlock(config, "location\\s+/api/");

        assertTrue(apiBlock.contains("proxy_pass http://127.0.0.1:8081;"));
    }

    @Test
    void blocksSpringMatrixParameterVariantsWithoutMatchingSimilarBusinessPaths() throws IOException {
        String config = Files.readString(NGINX_CONFIG, StandardCharsets.UTF_8);
        String regexBlock = locationBlock(
                config,
                "location\\s+~\\s+\"" + Pattern.quote(MATRIX_PARAMETER_OCR_PATTERN) + "\"");
        Pattern denyPattern = Pattern.compile(MATRIX_PARAMETER_OCR_PATTERN);

        assertTrue(regexBlock.matches("(?s).*return\\s+(403|404);.*"));
        assertFalse(regexBlock.contains("proxy_pass"));
        assertTrue(config.indexOf("location ~ \"" + MATRIX_PARAMETER_OCR_PATTERN + "\"")
                < config.indexOf("location /api/"));

        List<String> blockedPaths = List.of(
                "/api;edge=1/v1/internal/ocr/liteparse",
                "/api/v1;probe=value/internal/ocr/liteparse",
                "/api/v1/internal;probe/ocr/liteparse",
                "/api/v1/internal/ocr;probe=value/liteparse",
                "/api/v1;a=1/internal;b=2/ocr;c=3/liteparse",
                "/api/v1/internal;a=1;b=2/ocr/liteparse",
                "/api/v1%3Bprobe%3Dvalue/internal/ocr/liteparse",
                "/api/v1/internal%3bprobe/ocr%3Bmode%3Dfast/liteparse");
        for (String path : blockedPaths) {
            assertTrue(
                    denyPattern.matcher(normalizeNginxUri(path)).find(),
                    "矩阵参数变体未被阻断: " + path);
        }

        List<String> allowedBusinessPaths = List.of(
                "/api/v1/users/login",
                "/api/v1/internal-tools/ocr/liteparse",
                "/api/v1/internal/ocr-tools/liteparse",
                "/api/v1/internal;probe=1/other/liteparse");
        for (String path : allowedBusinessPaths) {
            assertFalse(
                    denyPattern.matcher(normalizeNginxUri(path)).find(),
                    "相似非 OCR 路径被误伤: " + path);
        }
    }

    private String locationBlock(String config, String locationPattern) {
        Matcher matcher = Pattern.compile(locationPattern + "\\s*\\{(?<body>[^}]*)}")
                .matcher(config);
        assertTrue(matcher.find(), "缺少预期的 Nginx location: " + locationPattern);
        return matcher.group("body");
    }

    private String normalizeNginxUri(String uri) {
        return uri.replaceAll("(?i)%3b", ";")
                .replaceAll("(?i)%3d", "=");
    }
}

package com.yizhaoqi.smartpai.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NginxSecurityContractTest {

    private static final Path NGINX_CONFIG = Path.of("docs", "nginx.conf");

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

    private String locationBlock(String config, String locationPattern) {
        Matcher matcher = Pattern.compile(locationPattern + "\\s*\\{(?<body>[^}]*)}")
                .matcher(config);
        assertTrue(matcher.find(), "缺少预期的 Nginx location: " + locationPattern);
        return matcher.group("body");
    }
}

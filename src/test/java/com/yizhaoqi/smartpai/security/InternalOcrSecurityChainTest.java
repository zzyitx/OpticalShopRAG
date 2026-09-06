package com.yizhaoqi.smartpai.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.JwtAuthenticationFilter;
import com.yizhaoqi.smartpai.config.OrgTagAuthorizationFilter;
import com.yizhaoqi.smartpai.config.SecurityConfig;
import com.yizhaoqi.smartpai.controller.InternalOcrController;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.AliyunOcrService;
import com.yizhaoqi.smartpai.service.CustomUserDetailsService;
import com.yizhaoqi.smartpai.service.LiteParseOcrAdapterService;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

/** 使用生产 SecurityConfig 和真实 token 校验验证 OCR HTTP 边界，不访问外部 OCR。 */
class InternalOcrSecurityChainTest extends InternalOcrSecurityChainTestSupport {

    @BeforeEach
    void replaceExternalRecognitionOnly() {
        doReturn(new ObjectMapper().createObjectNode().put("Content", "已识别文字"))
                .when(aliyunOcrService).recognize(any(byte[].class));
    }

    @Test
    void usesProductionJwtOrganizationAndAuthorizationFilters() {
        FilterChainProxy proxy = context.getBean("springSecurityFilterChain", FilterChainProxy.class);
        var filters = proxy.getFilters(OCR_PATH);
        int jwt = indexOf(filters, JwtAuthenticationFilter.class);
        int organization = indexOf(filters, OrgTagAuthorizationFilter.class);
        int authorization = indexOf(filters, AuthorizationFilter.class);

        assertTrue(jwt >= 0 && organization > jwt && authorization > organization);
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.0.0.2", "::1", "0:0:0:0:0:0:0:1"})
    void loopbackWithCorrectTokenCanRecognizeWithoutJwt(String remoteAddress) throws Exception {
        mvc.perform(ocrRequest(OCR_PATH, remoteAddress).param("token", CALLBACK_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].text").value("已识别文字"));
        verify(aliyunOcrService).recognize(any(byte[].class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/internal/ocr/liteparse/", "/api/v1/internal/ocr/liteparse/ocr"})
    void callbackAliasesKeepTheSameSecurityBoundary(String path) throws Exception {
        mvc.perform(ocrRequest(path, "127.0.0.1").param("token", CALLBACK_TOKEN))
                .andExpect(status().isOk());
        mvc.perform(ocrRequest(path, "198.51.100.23").param("token", CALLBACK_TOKEN))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"198.51.100.23", "10.0.0.4", "2001:db8::1"})
    void remotePeerWithCorrectTokenIsDeniedBeforeTokenValidation(String remoteAddress) throws Exception {
        mvc.perform(ocrRequest(OCR_PATH, remoteAddress).param("token", CALLBACK_TOKEN))
                .andExpect(status().isForbidden());
        verify(aliyunOcrService, never()).verifyCallbackToken(any());
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }

    @Test
    void spoofedForwardingHeadersCannotTurnRemotePeerIntoLoopback() throws Exception {
        mvc.perform(ocrRequest(OCR_PATH, "198.51.100.23")
                        .param("token", CALLBACK_TOKEN)
                        .header("X-Forwarded-For", "127.0.0.1")
                        .header("X-Real-IP", "::1")
                        .header("Forwarded", "for=127.0.0.1;proto=http"))
                .andExpect(status().isForbidden());
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }

    @Test
    void loopbackWithoutCallbackTokenIsUnauthorized() throws Exception {
        mvc.perform(ocrRequest(OCR_PATH, "127.0.0.1"))
                .andExpect(status().isUnauthorized());
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "incorrect-token", "ocr-mvc-test-token ", "OCR-MVC-TEST-TOKEN"})
    void loopbackWithIncorrectCallbackTokenIsUnauthorized(String token) throws Exception {
        mvc.perform(ocrRequest(OCR_PATH, "127.0.0.1").param("token", token))
                .andExpect(status().isUnauthorized());
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }

    @Test
    void healthEndpointRequiresLoopbackAndCorrectToken() throws Exception {
        mvc.perform(healthRequest("127.0.0.1").param("token", CALLBACK_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.tokenRequired").value(true));
        mvc.perform(healthRequest("127.0.0.1")).andExpect(status().isUnauthorized());
        mvc.perform(healthRequest("127.0.0.1").param("token", "wrong"))
                .andExpect(status().isUnauthorized());
        mvc.perform(healthRequest("198.51.100.23").param("token", CALLBACK_TOKEN))
                .andExpect(status().isForbidden());
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }

    private int indexOf(java.util.List<jakarta.servlet.Filter> filters, Class<?> type) {
        for (int index = 0; index < filters.size(); index++) {
            if (type.isInstance(filters.get(index))) {
                return index;
            }
        }
        return -1;
    }
}

@TestPropertySource(properties = {"test.ocr.enabled=false", "test.ocr.callback-token="})
class InternalOcrDisabledSecurityChainTest extends InternalOcrSecurityChainTestSupport {

    @Test
    void disabledHealthAllowsLoopbackWithoutTokenAndReportsDisabledState() throws Exception {
        mvc.perform(healthRequest("127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.tokenRequired").value(false));
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }

    @Test
    void disabledRecognitionReturnsServiceUnavailableWithoutCallingExternalOcr() throws Exception {
        // 不 stub recognize：执行真实 disabled 分支，证明它在创建 SDK client 前终止。
        mvc.perform(ocrRequest(OCR_PATH, "127.0.0.1"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void disabledOcrStillRejectsRemoteAndSpoofedLoopbackRequests() throws Exception {
        mvc.perform(ocrRequest(OCR_PATH, "198.51.100.23").header("X-Forwarded-For", "127.0.0.1"))
                .andExpect(status().isForbidden());
        mvc.perform(healthRequest("198.51.100.23"))
                .andExpect(status().isForbidden());
        verify(aliyunOcrService, never()).recognize(any(byte[].class));
    }
}

@SpringJUnitWebConfig(InternalOcrSecurityChainTestSupport.OcrTestConfiguration.class)
abstract class InternalOcrSecurityChainTestSupport {
    static final String CALLBACK_TOKEN = "ocr-mvc-test-token";
    static final String OCR_PATH = "/api/v1/internal/ocr/liteparse";

    @Autowired
    WebApplicationContext context;

    @Autowired
    AliyunOcrService aliyunOcrService;

    // OCR 请求不使用 JWT 和文件仓储，只替换这些外部依赖，过滤器本身保持真实。
    @MockitoBean
    JwtUtils jwtUtils;

    @MockitoBean
    CustomUserDetailsService customUserDetailsService;

    @MockitoBean
    FileUploadRepository fileUploadRepository;

    MockMvc mvc;

    @BeforeEach
    void setUpSecurityChain() {
        reset(aliyunOcrService);
        mvc = webAppContextSetup(context).apply(springSecurity()).build();
    }

    MockHttpServletRequestBuilder ocrRequest(String path, String remoteAddress) {
        return multipart(path)
                .file(new MockMultipartFile("file", "page.png", "image/png", new byte[]{1, 2, 3}))
                .with(request -> {
                    request.setRemoteAddr(remoteAddress);
                    return request;
                });
    }

    MockHttpServletRequestBuilder healthRequest(String remoteAddress) {
        return post("/api/v1/internal/ocr/aliyun/health").with(request -> {
            request.setRemoteAddr(remoteAddress);
            return request;
        });
    }

    @TestConfiguration
    @EnableWebMvc
    @Import({SecurityConfig.class, JwtAuthenticationFilter.class, OrgTagAuthorizationFilter.class,
            InternalOcrAuthorizationManager.class, InternalOcrController.class, LiteParseOcrAdapterService.class})
    static class OcrTestConfiguration {
        @Bean
        AliyunOcrService aliyunOcrService(
                @Value("${test.ocr.enabled:true}") boolean enabled,
                @Value("${test.ocr.callback-token:ocr-mvc-test-token}") String callbackToken) {
            return spy(new AliyunOcrService(new ObjectMapper(), enabled, "unused.invalid",
                    "test-access-key", "test-access-secret", "Advanced", "points",
                    true, false, false, false, 100, 100, callbackToken));
        }

    }
}

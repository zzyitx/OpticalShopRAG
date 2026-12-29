package com.yizhaoqi.smartpai.security;

import com.yizhaoqi.smartpai.config.JwtAuthenticationFilter;
import com.yizhaoqi.smartpai.config.OrgTagAuthorizationFilter;
import com.yizhaoqi.smartpai.config.SecurityConfig;
import com.yizhaoqi.smartpai.controller.RechargeController;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.CustomUserDetailsService;
import com.yizhaoqi.smartpai.service.RechargeService;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

@SpringJUnitWebConfig(RechargeCallbackSecurityTest.Config.class)
class RechargeCallbackSecurityTest {
    @TestConfiguration
    @EnableWebMvc
    @Import({SecurityConfig.class, JwtAuthenticationFilter.class, OrgTagAuthorizationFilter.class,
            InternalOcrAuthorizationManager.class, RechargeController.class})
    static class Config {}

    @MockitoBean JwtUtils jwt;
    @MockitoBean CustomUserDetailsService users;
    @MockitoBean FileUploadRepository files;
    @MockitoBean RechargeService service;

    @Test
    void onlyNotificationPostCanReachPaymentVerificationWithoutUserSession(@Autowired WebApplicationContext ctx)
            throws Exception {
        var mvc = webAppContextSetup(ctx).apply(springSecurity()).build();
        String path = "/api/v1/recharge/pay-callback";
        mvc.perform(post(path).header("Wechatpay-Serial", "test").content("{}")).andExpect(status().isOk());
        verify(service).handlePayCallback(any());
        mvc.perform(get(path)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/recharge/create-order")).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/recharge/orders")).andExpect(status().isForbidden());
        verifyNoMoreInteractions(service);
    }
}

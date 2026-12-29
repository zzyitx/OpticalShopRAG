package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.WxPayConfig;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.utils.HttpRequestUtil;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class WxPayServiceTest {
    @Test
    void disabledProviderRejectsEveryOperationBeforeUsingClientOrReadingNotification() {
        WxPayService wx = new WxPayService(new WxPayConfig());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE,
                assertThrows(CustomException.class, () -> wx.queryOrder("order")).getStatus());
        assertThrows(CustomException.class, () -> wx.createOrder(new WxPayService.PayOrderReq("order", "test", 50)));
        assertThrows(CustomException.class, () -> wx.payCallback(new MockHttpServletRequest()));
    }

    @Test
    void callbackBodyPreservesLineEndingsAndUtf8ForSignatureVerification() {
        var request = new MockHttpServletRequest();
        String body = "{\r\n  \"summary\": \"成功\"\n}\n";
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        assertEquals(body, HttpRequestUtil.readReqData(request));
    }
}

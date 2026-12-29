package com.yizhaoqi.smartpai.service;

import com.wechat.pay.java.core.RSAAutoCertificateConfig;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.nativepay.NativePayService;
import com.wechat.pay.java.service.payments.nativepay.model.Amount;
import com.wechat.pay.java.service.payments.nativepay.model.PrepayRequest;
import com.wechat.pay.java.service.payments.nativepay.model.PrepayResponse;
import com.wechat.pay.java.service.payments.nativepay.model.QueryOrderByOutTradeNoRequest;
import com.wechat.pay.java.service.payments.nativepay.model.SceneInfo;
import com.yizhaoqi.smartpai.config.WxPayConfig;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.utils.HttpRequestUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.experimental.Accessors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;

/**
 * 微信支付服务
 * @author YiHui
 * @date 2026/3/18
 */
@Service
public class WxPayService {

    // 订单过期时间，官方默认有效期为2小时，这里我们设置为100分钟
    private final static int PAY_EXPIRE_TIME = 100 * 60 * 1000;

    private final WxPayConfig wxPayConfig;
    private final NativePayService nativePayService;
    private final NotificationParser notificationParser;

    public WxPayService(WxPayConfig wxPayConfig) {
        this.wxPayConfig = wxPayConfig;
        if (wxPayConfig.isEnable()) {
            RSAAutoCertificateConfig config = new RSAAutoCertificateConfig.Builder()
                    .merchantId(wxPayConfig.getMerchantId())
                    .privateKey(wxPayConfig.getPrivateKeyContent())
                    .merchantSerialNumber(wxPayConfig.getMerchantSerialNumber())
                    .apiV3Key(wxPayConfig.getApiV3Key())
                    .build();
            nativePayService = new NativePayService.Builder().config(config).build();
            // 通知和查单共享自动更新的证书配置，每次通知仍由 SDK 验签和解密。
            notificationParser = new NotificationParser(config);
        } else {
            nativePayService = null;
            notificationParser = null;
        }
    }

    private void requireEnabled() {
        if (nativePayService == null) {
            throw new CustomException("微信支付未启用", HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    /**
     * 唤起支付
     */
    public PrePayInfoResBo createOrder(PayOrderReq payReq) {
        requireEnabled();
        String prePayId = createPayOrder(payReq);
        return buildPayInfo(payReq, prePayId);
    }

    /**
     * native 支付，生成扫描支付二维码唤起微信支付页面
     *
     * @return 形如 wx://xxx 的支付二维码
     */
    private String createPayOrder(PayOrderReq payReq) {
        PrepayRequest request = new PrepayRequest();
        request.setAppid(wxPayConfig.getAppId());
        request.setMchid(wxPayConfig.getMerchantId());
        request.setDescription(payReq.description());
        request.setNotifyUrl(wxPayConfig.getPayNotifyUrl());
        request.setOutTradeNo(payReq.tradeNo());

        Amount amount = new Amount();
        amount.setTotal(payReq.amount());
        amount.setCurrency("CNY");
        request.setAmount(amount);

        SceneInfo sceneInfo = new SceneInfo();
        sceneInfo.setPayerClientIp(HttpRequestUtil.getClientIp());
        request.setSceneInfo(sceneInfo);

        PrepayResponse response = nativePayService.prepay(request);
        return response.getCodeUrl();
    }

    /**
     * 补齐支付信息
     *
     * @param payReq   支付请求参数
     * @param prePayId 微信返回的支付唤起code
     */
    private PrePayInfoResBo buildPayInfo(PayOrderReq payReq, String prePayId) {
        PrePayInfoResBo prePay = new PrePayInfoResBo();
        prePay.setOutTradeNo(payReq.tradeNo());
        prePay.setAppId(wxPayConfig.getAppId());
        prePay.setPrePayId(prePayId);
        prePay.setExpireTime(System.currentTimeMillis() + PAY_EXPIRE_TIME);
        return prePay;
    }

    public PayCallbackBo queryOrder(String outTradeNo) {
        requireEnabled();
        QueryOrderByOutTradeNoRequest request = new QueryOrderByOutTradeNoRequest();
        request.setMchid(wxPayConfig.getMerchantId());
        request.setOutTradeNo(outTradeNo);
        Transaction transaction = nativePayService.queryOrderByOutTradeNo(request);
        return toBo(transaction);
    }


    /**
     * 微信支付回调
     */
    public PayCallbackBo payCallback(HttpServletRequest request) {
        requireEnabled();
        RequestParam requestParam = new RequestParam.Builder()
                .serialNumber(request.getHeader("Wechatpay-Serial"))
                .nonce(request.getHeader("Wechatpay-Nonce"))
                .timestamp(request.getHeader("Wechatpay-Timestamp"))
                .signature(request.getHeader("Wechatpay-Signature"))
                .body(HttpRequestUtil.readReqData(request))
                .build();
        return toBo(notificationParser.parse(requestParam, Transaction.class));
    }

    private PayCallbackBo toBo(Transaction transaction) {
        if (!wxPayConfig.getMerchantId().equals(transaction.getMchid())
                || !wxPayConfig.getAppId().equals(transaction.getAppid())) {
            throw new CustomException("支付商户或应用不匹配", HttpStatus.BAD_REQUEST);
        }
        String outTradeNo = transaction.getOutTradeNo();
        RechargeStatusEnum payStatus = switch (transaction.getTradeState()) {
            case SUCCESS -> RechargeStatusEnum.SUCCEED;
            case NOTPAY -> RechargeStatusEnum.NOT_PAY;
            case USERPAYING -> RechargeStatusEnum.PAYING;
            default -> RechargeStatusEnum.FAIL;
        };
        var amount = transaction.getAmount();
        if (payStatus == RechargeStatusEnum.SUCCEED && (amount == null || !"CNY".equals(amount.getCurrency())
                || amount.getTotal() == null || amount.getTotal() <= 0)) {
            throw new CustomException("支付金额或币种无效", HttpStatus.BAD_REQUEST);
        }
        Long payTime = transaction.getSuccessTime() != null ? wxDayToTimestamp(transaction.getSuccessTime()) : null;
        return new PayCallbackBo(outTradeNo, payTime, transaction.getTransactionId(), payStatus,
                amount == null ? null : amount.getTotal());
    }

    /**
     * 微信的支付时间，转时间戳 "2018-06-08T10:34:56+08:00"
     */
    public static Long wxDayToTimestamp(String day) {
        return OffsetDateTime.parse(day).toInstant().toEpochMilli();
    }


    public enum RechargeStatusEnum {
        NOT_PAY, PAYING, SUCCEED, FAIL
    }

    public record PayOrderReq(
            /**
             * 业务单号
             */
            String tradeNo,
            /**
             * 订单描述
             */
            String description,
            /**
             * 订单金额，单位分
             */
            int amount) {
    }

    public record PayCallbackBo(
            /**
             * 传递给支付系统的唯一外部单号
             */
            String outTradeNo,
            /**
             * 支付成功时间
             */
            Long successTime,

            /**
             * 三方流水编号
             */
            String thirdTransactionId,

            /**
             * 支付状态
             */
            RechargeStatusEnum payStatus,
            /** 渠道订单总金额（分），与商户订单核对，不使用优惠后的付款人金额。 */
            Integer total) {
    }

    /**
     * 支付业务对象
     * @author YiHui
     * @date 2026/3/18
     */
    @Data
    @Accessors(chain = true)
    public static class PrePayInfoResBo {
        /**
         * 传递给三方的外部系统编号
         */
        private String outTradeNo;

        /**
         * 应用: appId
         */
        private String appId;

        /**
         * 时间戳信息
         */
        private String nonceStr;

        private String prePackage;

        private String paySign;

        private String timeStamp;

        private String signType;

        /**
         * jsapi：返回的是用于唤起支付的 prePayId
         * h5: 返回的是微信收银台中间页 url，用于访问之后唤起微信客户端的支付页面
         * native: 返回的是形如 weixin:// 的文本，用于生成二维码给微信扫一扫支付
         */
        private String prePayId;

        /**
         * prePayId的失效的时间戳
         */
        private Long expireTime;
    }
}

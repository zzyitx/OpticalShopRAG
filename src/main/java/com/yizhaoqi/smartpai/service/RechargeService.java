package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.RechargeOrder;
import com.yizhaoqi.smartpai.model.RechargeOrder.OrderStatus;
import com.yizhaoqi.smartpai.model.RechargePackage;
import com.yizhaoqi.smartpai.repository.RechargeOrderRepository;
import com.yizhaoqi.smartpai.repository.RechargePackageRepository;
import com.yizhaoqi.smartpai.utils.PriceUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;

/**
 * 充值服务
 * @author YiHui
 * @date 2026/3/18
 */
@Service
@RequiredArgsConstructor
public class RechargeService {

    private final WxPayService wxPayService;
    private final RechargePackageRepository packageRepository;
    private final RechargeOrderRepository orderRepository;
    private final UserTokenService userTokenService;
    private final PlatformTransactionManager transactionManager;

    /**
     * 获取所有启用的充值套餐
     */
    public List<RechargePackage> getAllPackages() {
        return packageRepository.findAllByEnabledTrueAndDeletedFalseAndPackagePriceGreaterThanOrderBySortOrderAsc(1L);
    }

    /**
     * 创建充值订单
     *
     * @param userId 用户 ID
     * @param packageId 套餐 ID（可选，如果为空则为自定义充值）
     * @param customAmount 自定义充值金额（单位分，仅在 packageId 为空时有效）
     * @return 支付唤起信息
     */
    @Transactional(rollbackFor = Exception.class)
    public WxPayService.PrePayInfoResBo createRechargeOrder(
            String userId,
            Integer packageId,
            Long customAmount) {

        boolean custom = packageId == null || packageId == 0;
        // 一分套餐只用于折算，不可从旧页面或按 ID 直接购买。
        RechargePackage pkg = custom
                ? packageRepository.findByPackagePriceAndEnabledIsTrueAndDeletedFalse(1)
                    .orElseThrow(() -> new CustomException("未配置自定义充值套餐", HttpStatus.BAD_REQUEST))
                : packageRepository.findById(packageId)
                    .filter(p -> Boolean.TRUE.equals(p.getEnabled()) && Boolean.FALSE.equals(p.getDeleted())
                            && p.getPackagePrice() > 1)
                    .orElseThrow(() -> new CustomException("套餐不存在或已下架", HttpStatus.BAD_REQUEST));
        Long amount = custom ? customAmount : pkg.getPackagePrice();
        if (amount == null || amount <= 0 || amount > Integer.MAX_VALUE) {
            throw new CustomException("充值金额无效", HttpStatus.BAD_REQUEST);
        }
        long factor = custom ? amount : 1;
        long llmToken;
        long embeddingToken;
        try {
            llmToken = Math.multiplyExact(factor, pkg.getLlmToken());
            embeddingToken = Math.multiplyExact(factor, pkg.getEmbeddingToken());
        } catch (ArithmeticException e) {
            throw new CustomException("充值 Token 数量超过系统上限", HttpStatus.BAD_REQUEST);
        }
        validateEntitlements(llmToken, embeddingToken);
        String description = custom ? "【派聪明】自定义充值￥" + PriceUtil.toYuanPrice(amount) + "元"
                : "【派聪明】充值套餐：" + pkg.getPackageName();
        String tradeNo = generateTradeNo(userId);
        RechargeOrder order = new RechargeOrder();
        order.setTradeNo(tradeNo);
        order.setUserId(userId);
        order.setPackageId(packageId != null ? packageId : 0); // 0 表示自定义充值
        order.setAmount(amount);
        order.setLlmToken(llmToken);
        order.setEmbeddingToken(embeddingToken);
        order.setStatus(OrderStatus.NOT_PAY);
        order.setDescription(description);
        order.setWxTransactionId("");

        orderRepository.save(order);
        return wxPayService.createOrder(new WxPayService.PayOrderReq(tradeNo, description, Math.toIntExact(amount)));
    }

    private void validateEntitlements(long llm, long embedding) {
        if (llm < 0 || embedding < 0 || (llm == 0 && embedding == 0)) {
            throw new CustomException("充值套餐权益无效", HttpStatus.BAD_REQUEST);
        }
    }

    public void handlePayCallback(HttpServletRequest request) {
        settle(wxPayService.payCallback(request));
    }

    /**
     * 查询用户订单列表
     */
    public List<RechargeOrder> getUserOrders(String userId, OrderStatus status) {
        if (status != null) {
            return orderRepository.findByUserIdAndStatusOrderByCreatedAtDesc(userId, status);
        }
        return orderRepository.findByUserIdOrderByCreatedAtDesc(userId);
    }

    public RechargeOrder checkOrderPayStatus(String tradeNo, String userId) {
        // 调用支付渠道之前先验证归属。已结算的订单无需再次查单。
        OrderStatus status = orderRepository.findOwnedStatus(tradeNo, userId)
                .orElseThrow(() -> new CustomException("无权查看该订单", HttpStatus.FORBIDDEN));
        if (status == OrderStatus.SUCCEED || status == OrderStatus.CANCELLED) {
            return orderRepository.findByTradeNoAndUserId(tradeNo, userId)
                    .orElseThrow(() -> new CustomException("订单不存在", HttpStatus.NOT_FOUND));
        }
        var result = wxPayService.queryOrder(tradeNo);
        if (!tradeNo.equals(result.outTradeNo())) {
            throw new CustomException("支付订单号不匹配", HttpStatus.BAD_REQUEST);
        }
        return settle(result);
    }

    private RechargeOrder settle(WxPayService.PayCallbackBo result) {
        // 远端查询和验签完成后才开启事务，通知与查单竞争同一行锁。订单和两类流水一起提交。
        TransactionTemplate settlement = new TransactionTemplate(transactionManager);
        // 账务服务加入本事务，需要在等待用户锁后看到前一笔已提交的余额。
        settlement.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return settlement.execute(tx -> {
            RechargeOrder order = orderRepository.findForUpdateByTradeNo(result.outTradeNo())
                    .orElseThrow(() -> new CustomException("订单不存在", HttpStatus.BAD_REQUEST));
            OrderStatus status = order.getStatus();
            if (status == OrderStatus.SUCCEED || status == OrderStatus.CANCELLED) {
                return order;
            }
            switch (result.payStatus()) {
                case SUCCEED -> creditPaidOrder(order, result);
                case FAIL -> order.setStatus(OrderStatus.FAIL);
                case PAYING -> {
                    if (status == OrderStatus.NOT_PAY) {
                        order.setStatus(OrderStatus.PAYING);
                    }
                }
                case NOT_PAY -> { /* 迟到的待支付结果不能回退支付中或失败状态。 */ }
            }
            return order;
        });
    }

    private void creditPaidOrder(RechargeOrder order, WxPayService.PayCallbackBo result) {
        if (result.total() == null || result.total().longValue() != order.getAmount()
                || result.successTime() == null || result.thirdTransactionId() == null
                || result.thirdTransactionId().isBlank()) {
            throw new CustomException("支付金额不匹配或交易信息缺失", HttpStatus.BAD_REQUEST);
        }
        validateEntitlements(order.getLlmToken(), order.getEmbeddingToken());
        order.setStatus(OrderStatus.SUCCEED);
        order.setWxTransactionId(result.thirdTransactionId());
        order.setPayTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(result.successTime()), ZoneOffset.ofHours(8)));
        // 金额与数量以创建订单时的快照为准，流水保留对应的业务单号。
        userTokenService.addTokens(order.getUserId(), order.getLlmToken(), order.getEmbeddingToken(),
                "购买套餐充值", order.getTradeNo());
    }

    /**
     * 生成业务单号
     */
    private String generateTradeNo(String userId) {
        String date = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        String time = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HHmmss"));
        String u = String.format("%06d", Long.parseLong(userId)).substring(0, 6);
        String random = String.format("%04d", new Random().nextInt(10000));
        return "R" + date + time + u + random;
    }
}

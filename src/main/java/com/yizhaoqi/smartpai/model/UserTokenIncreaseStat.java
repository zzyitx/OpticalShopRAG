package com.yizhaoqi.smartpai.model;

/**
 * 按用户和 Token 类型汇总充值量、已结算请求数与净余额。请求数为 null 表示没有消费流水。
 */
public record UserTokenIncreaseStat(
        String userId,
        UserTokenRecord.TokenType tokenType,
        Long totalAmount,
        Long settledRequests,
        Long balance
) {
}

package com.yizhaoqi.smartpai.model;

/**
 * 按用户和 Token 类型汇总充值量和已结算请求数，后者为 null 表示没有消费流水。
 */
public record UserTokenIncreaseStat(
        String userId,
        UserTokenRecord.TokenType tokenType,
        Long totalAmount,
        Long settledRequests
) {
    public UserTokenIncreaseStat(String userId, UserTokenRecord.TokenType tokenType, Long totalAmount) {
        this(userId, tokenType, totalAmount, null);
    }
}

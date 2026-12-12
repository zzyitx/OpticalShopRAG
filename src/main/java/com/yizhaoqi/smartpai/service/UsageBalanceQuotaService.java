package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.exception.RateLimitExceededException;
import com.yizhaoqi.smartpai.model.DailyReqCountStat;
import com.yizhaoqi.smartpai.model.DailyUsageStat;
import com.yizhaoqi.smartpai.model.UserTokenIncreaseStat;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class UsageBalanceQuotaService extends UsageQuotaService {

    private static final Logger logger = LoggerFactory.getLogger(UsageBalanceQuotaService.class);

    private final UserTokenService userTokenService;

    public UsageBalanceQuotaService(StringRedisTemplate stringRedisTemplate,
                                    UsageQuotaProperties properties,
                                    UserTokenService userTokenService
    ) {
        super(stringRedisTemplate, properties);
        this.userTokenService = userTokenService;
    }

    public TokenReservation reserveLlmTokens(String userId, int estimatedPromptTokens, int maxCompletionTokens) {
        if (!isQuotaManaged(userId)) {
            return TokenReservation.noop("llm", userId);
        }

        int reserveTokens = Math.max(estimatedPromptTokens, 0) + Math.max(maxCompletionTokens, 0);
        reserveTokens = Math.max(reserveTokens, 1);

        // 检查用户余额是否充足
        if (!userTokenService.hasEnoughLlmTokens(userId, reserveTokens)) {
            Long balance = userTokenService.getLlmTokenBalance(userId);
            throw new RateLimitExceededException(
                    "LLM Token 余额不足，预估需要：" + reserveTokens + ", 当前余额：" + balance, 0);
        }

        // 用户余额模式下，不需要实际的 Redis 预留操作，只需要返回一个标记对象
        // 实际扣减在 settleReservation 中进行，因此也不需要进行异常的恢复逻辑
        return new TokenReservation(
                "llm", userId, "", "",
                reserveTokens, reserveTokens,
                0, false, true
        );
    }

    public TokenReservation reserveEmbeddingTokens(String userId, List<String> texts) {
        if (!isQuotaManaged(userId)) {
            return TokenReservation.noop("embedding", userId);
        }

        int estimatedTokens = Math.max(estimateEmbeddingTokens(texts), 1);

        // 检查用户余额是否充足
        if (!userTokenService.hasEnoughEmbeddingTokens(userId, estimatedTokens)) {
            Long balance = userTokenService.getEmbeddingTokenBalance(userId);
            throw new RateLimitExceededException(
                    "Embedding Token 余额不足，预估需要：" + estimatedTokens + ", 当前余额：" + balance, 0);
        }

        // 用户余额模式下，不需要实际的 Redis 预留操作
        return new TokenReservation(
                "embedding", userId, "", "",
                estimatedTokens, estimatedTokens,
                0, false, true
        );
    }

    /**
     * 记录用户聊天请求次数
     * @param userId
     */
    @Transactional(rollbackFor = Exception.class)
    public void recordChatRequest(String userId) {
        if (!isQuotaManaged(userId)) {
            return;
        }

        userTokenService.updateUserDailyChatCount(userId, LocalDate.now());
    }

    /**
     * 结算用户的token消耗
     *
     * @param reservation
     * @param actualTokens
     */
    @Transactional(rollbackFor = Exception.class)
    public void settleReservation(TokenReservation reservation, int actualTokens) {
        if (reservation == null || reservation.noop()) {
            return;
        }

        if (reservation.quotaKey().isBlank()) {
            if (actualTokens <= 0) {
                return;
            }

            // 结算用户的token消耗
            try {
                // 更新总的请求次数
                userTokenService.incrementUserTotalRequestCount(reservation.scope(), reservation.userId());

                // 根据消耗token扣减用户余额
                if ("llm".equals(reservation.scope())) {
                    userTokenService.consumeLlmTokens(reservation.userId(), actualTokens);
                    logger.info("用户 {} 结算 LLM Token: {}, 剩余额度从预留中扣减",
                            reservation.userId(), actualTokens);
                } else if ("embedding".equals(reservation.scope())) {
                    userTokenService.consumeEmbeddingTokens(reservation.userId(), actualTokens);
                    logger.info("用户 {} 结算 Embedding Token: {}, 剩余额度从预留中扣减",
                            reservation.userId(), actualTokens);
                }
            } catch (Exception e) {
                logger.error("结算用户 Token 失败：userId={}, scope={}, tokens={}",
                        reservation.userId(), reservation.scope(), actualTokens, e);
                throw e;
            }
        } else {
            super.settleReservation(reservation, actualTokens);
        }
    }


    /**
     * 获取用户使用情况快照（批量）。
     * 每批从 Redis 读取余额和旧计数，MySQL 分别汇总每日聊天数、充值量及已结算请求数。
     */
    @Override
    public Map<String, UserUsageSnapshot> getSnapshots(List<String> userIds) {
        Map<String, UserUsageSnapshot> result = new LinkedHashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return result;
        }

        // system 前缀账号不参与额度管理，不触发余额初始化
        List<String> managedIds = userIds.stream().filter(this::isQuotaManaged).toList();
        boolean anyQuotaEnabled = properties.getLlm().isEnabled() || properties.getEmbedding().isEnabled();
        // 两类额度均停用时只取每日聊天数，不为禁用视图引入 Redis/充值汇总的故障依赖
        UserTokenService.UserUsageCounters counters = anyQuotaEnabled
                ? userTokenService.getUserUsageCounters(managedIds)
                : new UserTokenService.UserUsageCounters(Map.of(), Map.of(), Map.of(), Map.of());
        LocalDate today = LocalDate.now();
        Map<String, Long> chatCounts = userTokenService.getUserDailyChatCounts(userIds, today);

        Map<String, UserTokenIncreaseStat> llmStats = new HashMap<>();
        Map<String, UserTokenIncreaseStat> embeddingStats = new HashMap<>();
        if (anyQuotaEnabled) {
            for (UserTokenIncreaseStat stat : userTokenService.getUserIncreaseStats(managedIds)) {
                if (stat.tokenType() == UserTokenRecord.TokenType.LLM) {
                    llmStats.put(stat.userId(), stat);
                } else if (stat.tokenType() == UserTokenRecord.TokenType.EMBEDDING) {
                    embeddingStats.put(stat.userId(), stat);
                }
            }
        }

        String day = today.format(DAY_FORMATTER);
        for (String userId : userIds) {
            result.put(userId, new UserUsageSnapshot(
                    day,
                    chatCounts.getOrDefault(userId, 0L),
                    buildQuotaView(userId, properties.getLlm(),
                            counters.llmBalances().getOrDefault(userId, 0L),
                            llmStats.get(userId),
                            counters.llmRequestCounts().getOrDefault(userId, 0L)),
                    buildQuotaView(userId, properties.getEmbedding(),
                            counters.embeddingBalances().getOrDefault(userId, 0L),
                            embeddingStats.get(userId),
                            counters.embeddingRequestCounts().getOrDefault(userId, 0L))
            ));
        }
        return result;
    }

    /**
     * 由批量取回的余额/充值总量/请求数构建额度视图；usedTokens = 总充值 - 当前余额。
     */
    private QuotaView buildQuotaView(String userId, UsageQuotaProperties.DailyTokenQuota quota,
                                     long balance, UserTokenIncreaseStat stat, long cachedRequests) {
        if (!isQuotaManaged(userId) || !quota.isEnabled()) {
            return new QuotaView(false, 0, 0, 0, 0);
        }
        long limit = stat == null ? 0L : stat.totalAmount();
        // Redis 重建后计数可能从零重新累加；只有缺少消费流水时才回退到旧计数。
        long requests = stat != null && stat.settledRequests() != null ? stat.settledRequests() : cachedRequests;
        return new QuotaView(true, limit - balance, limit, balance, requests);
    }

    /** 余额模式按流水日期聚合全体用户，缺少记录的日期补零。 */
    @Override
    public List<DailyUsageAggregate> getDailyAggregates(List<String> userIds, int days) {
        int normalizedDays = Math.max(1, Math.min(days, properties.getRetentionDays()));
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        LocalDate startDay = today.minusDays(normalizedDays - 1);

        // 查询所有用户，在这个时间段内的数据统计
        List<DailyUsageStat> llmStat = userTokenService.getDailyStatsByType(startDay, today, UserTokenRecord.TokenType.LLM);
        List<DailyUsageStat> embeddingStat = userTokenService.getDailyStatsByType(startDay, today, UserTokenRecord.TokenType.EMBEDDING);

        List<DailyReqCountStat> reqCountStat = userTokenService.getDailyReqCountStats(startDay, today);

        // 将上面的数据，聚合成结果返回，需要开始时间到结束时间，如果中间缺了日期，则需要自动补全
        List<DailyUsageAggregate> result = new ArrayList<>();

        // 构建日期到统计数据的映射
        java.util.Map<LocalDate, DailyUsageStat> llmStatMap = llmStat.stream()
                .collect(java.util.stream.Collectors.toMap(
                        DailyUsageStat::recordDate,
                        stat -> stat,
                        (existing, replacement) -> existing
                ));

        java.util.Map<LocalDate, DailyUsageStat> embeddingStatMap = embeddingStat.stream()
                .collect(java.util.stream.Collectors.toMap(
                        DailyUsageStat::recordDate,
                        stat -> stat,
                        (existing, replacement) -> existing
                ));

        java.util.Map<LocalDate, DailyReqCountStat> reqCountStatMap = reqCountStat.stream()
                .collect(java.util.stream.Collectors.toMap(
                        DailyReqCountStat::recordDate,
                        stat -> stat,
                        (existing, replacement) -> existing
                ));

        // 遍历所有日期，生成聚合结果
        for (LocalDate day = startDay; !day.isAfter(today); day = day.plusDays(1)) {
            String dayString = day.format(DAY_FORMATTER);

            DailyUsageStat llmStatForDay = llmStatMap.get(day);
            DailyUsageStat embeddingStatForDay = embeddingStatMap.get(day);
            DailyReqCountStat reqCountStatForDay = reqCountStatMap.get(day);

            result.add(new DailyUsageAggregate(
                    dayString,
                    reqCountStatForDay != null ? reqCountStatForDay.totalRequestCount() : 0L,
                    llmStatForDay != null ? llmStatForDay.totalAmount() : 0L,
                    llmStatForDay != null ? llmStatForDay.totalRequestCount() : 0L,
                    embeddingStatForDay != null ? embeddingStatForDay.totalAmount() : 0L,
                    embeddingStatForDay != null ? embeddingStatForDay.totalRequestCount() : 0L
            ));
        }

        return result;
    }
}

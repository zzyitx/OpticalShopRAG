package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.exception.RateLimitExceededException;
import com.yizhaoqi.smartpai.model.DailyReqCountStat;
import com.yizhaoqi.smartpai.model.DailyUsageStat;
import com.yizhaoqi.smartpai.model.UserTokenIncreaseStat;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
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

    private final UserTokenService userTokenService;

    public UsageBalanceQuotaService(StringRedisTemplate stringRedisTemplate,
                                    UsageQuotaProperties properties,
                                    UserTokenService userTokenService
    ) {
        super(stringRedisTemplate, properties);
        this.userTokenService = userTokenService;
    }

    @Override
    public TokenReservation reserveLlmTokens(String userId, int estimatedPromptTokens, int maxCompletionTokens) {
        if (!isQuotaManaged(userId) || !properties.getLlm().isEnabled()) {
            return TokenReservation.noop("llm", userId);
        }

        long reserveTokens = (long) Math.max(estimatedPromptTokens, 0) + Math.max(maxCompletionTokens, 0);
        reserveTokens = Math.max(reserveTokens, 1);

        long balance = userTokenService.getLlmTokenBalance(userId);
        if (balance < reserveTokens) {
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

    @Override
    public TokenReservation reserveEmbeddingTokens(String userId, List<String> texts) {
        if (!isQuotaManaged(userId) || !properties.getEmbedding().isEnabled()) {
            return TokenReservation.noop("embedding", userId);
        }

        int estimatedTokens = Math.max(estimateEmbeddingTokens(texts), 1);

        long balance = userTokenService.getEmbeddingTokenBalance(userId);
        if (balance < estimatedTokens) {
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
     */
    @Transactional(rollbackFor = Exception.class)
    public void recordChatRequest(String userId) {
        if (!isQuotaManaged(userId)) {
            return;
        }

        userTokenService.updateUserDailyChatCount(userId, LocalDate.now());
    }

    @Override
    public void abortReservation(TokenReservation reservation) {
        // 余额模式只在结算时扣款，不向空键返还额度。全网预算仍按原窗口规则回退。
        if (reservation != null && !reservation.quotaKey().isBlank()) {
            super.abortReservation(reservation);
        }
    }

    @Override
    public void settleReservation(TokenReservation reservation, int actualTokens) {
        if (reservation == null || reservation.noop()) {
            return;
        }
        if (!reservation.quotaKey().isBlank()) {
            super.settleReservation(reservation, actualTokens);
            return;
        }
        if (actualTokens <= 0) {
            return;
        }
        // 用户流水和计数的事务边界统一放在 UserTokenService，单项和组合预留均经过该代理。
        if ("llm".equals(reservation.scope())) {
            userTokenService.consumeLlmTokens(reservation.userId(), actualTokens);
        } else if ("embedding".equals(reservation.scope())) {
            userTokenService.consumeEmbeddingTokens(reservation.userId(), actualTokens);
        }
    }

    /**
     * 获取用户使用情况快照（批量）。
     * 已有流水的余额、充值量与请求数来自同一条汇总 SQL。Redis 只兼容尚无记录的旧值。
     */
    @Override
    public Map<String, UserUsageSnapshot> getSnapshots(List<String> userIds) {
        Map<String, UserUsageSnapshot> result = new LinkedHashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return result;
        }

        // system 前缀账号不参与额度管理，不触发余额初始化
        List<String> managedUserIds = filterManagedUserIds(userIds);
        boolean anyQuotaEnabled = properties.getLlm().isEnabled() || properties.getEmbedding().isEnabled();
        UserTokenService.UserUsageCounters counters;
        if (anyQuotaEnabled) {
            counters = userTokenService.getUserUsageCounters(managedUserIds);
        } else {
            // 两类额度均停用时只查每日聊天数，跳过 Redis 和充值汇总。
            counters = new UserTokenService.UserUsageCounters(Map.of(), Map.of(), Map.of(), Map.of());
        }
        LocalDate today = LocalDate.now();
        Map<String, Long> chatCounts = userTokenService.getUserDailyChatCounts(userIds, today);

        Map<String, UserTokenIncreaseStat> llmStatsMap = new HashMap<>();
        Map<String, UserTokenIncreaseStat> embeddingStatsMap = new HashMap<>();
        if (anyQuotaEnabled) {
            for (UserTokenIncreaseStat stat : userTokenService.getUserIncreaseStats(managedUserIds)) {
                if (stat.tokenType() == UserTokenRecord.TokenType.LLM) {
                    llmStatsMap.put(stat.userId(), stat);
                } else if (stat.tokenType() == UserTokenRecord.TokenType.EMBEDDING) {
                    embeddingStatsMap.put(stat.userId(), stat);
                }
            }
        }

        String day = today.format(DAY_FORMATTER);
        for (String userId : userIds) {
            long chatCount = chatCounts.getOrDefault(userId, 0L);
            long llmBalance = counters.llmBalances().getOrDefault(userId, 0L);
            long llmRequestCount = counters.llmRequestCounts().getOrDefault(userId, 0L);
            UserTokenIncreaseStat llmStat = llmStatsMap.get(userId);
            QuotaView llmView = buildQuotaView(userId, properties.getLlm(), llmBalance, llmStat, llmRequestCount);

            long embeddingBalance = counters.embeddingBalances().getOrDefault(userId, 0L);
            long embeddingRequestCount = counters.embeddingRequestCounts().getOrDefault(userId, 0L);
            UserTokenIncreaseStat embeddingStat = embeddingStatsMap.get(userId);
            QuotaView embeddingView = buildQuotaView(userId, properties.getEmbedding(), embeddingBalance,
                    embeddingStat, embeddingRequestCount);
            result.put(userId, new UserUsageSnapshot(day, chatCount, llmView, embeddingView));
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
        long limit = Math.max(balance, 0L);
        long requestCount = cachedRequests;
        if (stat != null) {
            limit = stat.totalAmount();
            balance = stat.balance();
            // Redis 重建后计数可能从零重新累加，有消费流水时必须以账本为准。
            if (stat.settledRequests() != null) {
                requestCount = stat.settledRequests();
            }
        }
        long usedTokens = limit - balance;
        return new QuotaView(true, usedTokens, limit, balance, requestCount);
    }

    /** 余额模式按流水日期聚合全体用户，缺少记录的日期补零。 */
    @Override
    public List<DailyUsageAggregate> getDailyAggregates(List<String> userIds, int days) {
        int normalizedDays = Math.max(1, Math.min(days, properties.getRetentionDays()));
        LocalDate today = LocalDate.now(ZoneId.systemDefault());
        LocalDate startDay = today.minusDays(normalizedDays - 1);

        List<DailyUsageStat> llmStats = userTokenService.getDailyStatsByType(startDay, today, UserTokenRecord.TokenType.LLM);
        List<DailyUsageStat> embeddingStats = userTokenService.getDailyStatsByType(startDay, today,
                UserTokenRecord.TokenType.EMBEDDING);
        List<DailyReqCountStat> chatStats = userTokenService.getDailyReqCountStats(startDay, today);

        // 同一天返回多条汇总时保留首条，避免重复计入。
        Map<LocalDate, DailyUsageStat> llmByDay = new HashMap<>();
        for (DailyUsageStat stat : llmStats) {
            llmByDay.putIfAbsent(stat.recordDate(), stat);
        }
        Map<LocalDate, DailyUsageStat> embeddingByDay = new HashMap<>();
        for (DailyUsageStat stat : embeddingStats) {
            embeddingByDay.putIfAbsent(stat.recordDate(), stat);
        }
        Map<LocalDate, DailyReqCountStat> chatsByDay = new HashMap<>();
        for (DailyReqCountStat stat : chatStats) {
            chatsByDay.putIfAbsent(stat.recordDate(), stat);
        }

        List<DailyUsageAggregate> result = new ArrayList<>(normalizedDays);
        for (LocalDate day = startDay; !day.isAfter(today); day = day.plusDays(1)) {
            String dayString = day.format(DAY_FORMATTER);
            DailyReqCountStat chat = chatsByDay.get(day);
            DailyUsageStat llm = llmByDay.get(day);
            DailyUsageStat embedding = embeddingByDay.get(day);
            long chatCount = chat == null ? 0L : chat.totalRequestCount();
            long llmTokens = llm == null ? 0L : llm.totalAmount();
            long llmRequests = llm == null ? 0L : llm.totalRequestCount();
            long embeddingTokens = embedding == null ? 0L : embedding.totalAmount();
            long embeddingRequests = embedding == null ? 0L : embedding.totalRequestCount();
            result.add(new DailyUsageAggregate(dayString, chatCount, llmTokens, llmRequests,
                    embeddingTokens, embeddingRequests));
        }

        return result;
    }
}

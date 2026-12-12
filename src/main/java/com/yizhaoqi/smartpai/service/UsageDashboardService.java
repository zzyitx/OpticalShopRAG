package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.repository.UserRepository.UserName;
import com.yizhaoqi.smartpai.service.UsageQuotaService.QuotaView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static com.yizhaoqi.smartpai.service.UsageQuotaService.USER_BATCH_SIZE;

public class UsageDashboardService {
    protected static final int RANK_LIMIT = 5;

    protected final UserRepository userRepository;
    private final UsageQuotaService usageQuotaService;

    public UsageDashboardService(UserRepository userRepository, UsageQuotaService usageQuotaService) {
        this.userRepository = userRepository;
        this.usageQuotaService = usageQuotaService;
    }

    public UsageOverview buildOverview(int days) {
        List<UserName> users = userRepository.findAllByOrderByIdAsc();
        List<String> userIds = users.stream().map(user -> user.id().toString()).toList();
        List<UsageRankingItem> llm = new ArrayList<>(RANK_LIMIT);
        List<UsageRankingItem> embedding = new ArrayList<>(RANK_LIMIT);
        List<UsageAlert> alerts = new ArrayList<>();

        // 按批消费快照，保留全量告警，但无需在内存中保存所有用户的额度明细。
        for (int start = 0; start < users.size(); start += USER_BATCH_SIZE) {
            int end = Math.min(start + USER_BATCH_SIZE, users.size());
            var snapshots = usageQuotaService.getSnapshots(userIds.subList(start, end));
            for (int i = start; i < end; i++) {
                var snapshot = snapshots.get(userIds.get(i));
                if (snapshot != null) {
                    collectUsage(users.get(i), "llm", snapshot.llm(), llm, alerts);
                    collectUsage(users.get(i), "embedding", snapshot.embedding(), embedding, alerts);
                }
            }
        }
        return overview(days, userIds, llm, embedding, alerts);
    }

    private void collectUsage(UserName user, String scope, QuotaView quota,
                              List<UsageRankingItem> ranking, List<UsageAlert> alerts) {
        if (quota.usedTokens() <= 0) {
            return;
        }

        // 榜单固定只有五项。同分排在已有用户之后，保持原稳定排序的截断规则。
        int index = 0;
        while (index < ranking.size() && ranking.get(index).usedTokens() >= quota.usedTokens()) {
            index++;
        }
        if (index < RANK_LIMIT) {
            if (ranking.size() == RANK_LIMIT) {
                ranking.remove(RANK_LIMIT - 1);
            }
            ranking.add(index, new UsageRankingItem(user.id().toString(), user.username(), scope,
                    quota.usedTokens(), quota.limitTokens(), quota.remainingTokens(), quota.requestCount()));
        }

        if (!quota.enabled() || quota.limitTokens() <= 0) {
            return;
        }
        double ratio = (double) quota.usedTokens() / quota.limitTokens();
        boolean exhausted = quota.remainingTokens() == 0;
        if (exhausted || ratio >= 0.8d) {
            alerts.add(new UsageAlert(exhausted ? "critical" : "warning", user.id().toString(), user.username(),
                    scope, quota.usedTokens(), quota.limitTokens(), quota.remainingTokens(), quota.requestCount(),
                    ratio, exhausted ? "今日额度已耗尽" : "今日额度已接近上限"));
        }
    }

    protected UsageOverview overview(int days, List<String> userIds, List<UsageRankingItem> llm,
                                     List<UsageRankingItem> embedding, List<UsageAlert> alerts) {
        int normalizedDays = days <= 7 ? 7 : 30;
        List<DailyUsagePoint> trends = usageQuotaService.getDailyAggregates(userIds, normalizedDays).stream()
                .map(item -> new DailyUsagePoint(item.day(), item.chatRequestCount(), item.llmUsedTokens(),
                        item.llmRequestCount(), item.embeddingUsedTokens(), item.embeddingRequestCount()))
                .toList();
        DailyUsagePoint today = trends.isEmpty()
                ? new DailyUsagePoint("", 0, 0, 0, 0, 0)
                : trends.get(trends.size() - 1);
        alerts.sort(Comparator.comparingInt((UsageAlert alert) -> alert.level().equals("critical") ? 0 : 1)
                .thenComparingDouble(UsageAlert::usageRatio).reversed());
        return new UsageOverview(normalizedDays, today, trends, List.copyOf(llm), List.copyOf(embedding), List.copyOf(alerts));
    }

    public record UsageOverview(
            int days,
            DailyUsagePoint today,
            List<DailyUsagePoint> trends,
            List<UsageRankingItem> llmRankings,
            List<UsageRankingItem> embeddingRankings,
            List<UsageAlert> alerts
    ) {
    }

    public record DailyUsagePoint(
            String day,
            long chatRequestCount,
            long llmUsedTokens,
            long llmRequestCount,
            long embeddingUsedTokens,
            long embeddingRequestCount
    ) {
    }

    public record UsageRankingItem(
            String userId,
            String username,
            String scope,
            long usedTokens,
            long limitTokens,
            long remainingTokens,
            long requestCount
    ) {
    }

    public record UsageAlert(
            String level,
            String userId,
            String username,
            String scope,
            long usedTokens,
            long limitTokens,
            long remainingTokens,
            long requestCount,
            double usageRatio,
            String message
    ) {
    }
}

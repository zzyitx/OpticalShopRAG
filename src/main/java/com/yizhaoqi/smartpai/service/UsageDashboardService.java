package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.repository.UserRepository.UserName;
import com.yizhaoqi.smartpai.service.UsageQuotaService.QuotaView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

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
        List<String> userIds = new ArrayList<>(users.size());
        for (UserName user : users) {
            userIds.add(user.id().toString());
        }
        List<UsageRankingItem> llm = new ArrayList<>(RANK_LIMIT);
        List<UsageRankingItem> embedding = new ArrayList<>(RANK_LIMIT);
        List<UsageAlert> alerts = new ArrayList<>();

        // 按批消费快照，保留全量告警，但无需在内存中保存所有用户的额度明细。
        for (int start = 0; start < users.size(); start += UsageQuotaService.USER_BATCH_SIZE) {
            int end = Math.min(start + UsageQuotaService.USER_BATCH_SIZE, users.size());
            Map<String, UsageQuotaService.UserUsageSnapshot> snapshots =
                    usageQuotaService.getSnapshots(userIds.subList(start, end));
            for (int i = start; i < end; i++) {
                UsageQuotaService.UserUsageSnapshot snapshot = snapshots.get(userIds.get(i));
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

        // 告警覆盖所有有用量的用户，不受榜单名额限制。
        insertIntoTopRanking(user, scope, quota, ranking);
        addAlertIfNeeded(user, scope, quota, alerts);
    }

    private void insertIntoTopRanking(UserName user, String scope, QuotaView quota, List<UsageRankingItem> ranking) {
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
    }

    private void addAlertIfNeeded(UserName user, String scope, QuotaView quota, List<UsageAlert> alerts) {
        if (!quota.enabled() || quota.limitTokens() <= 0) {
            return;
        }
        double ratio = (double) quota.usedTokens() / quota.limitTokens();
        String level;
        String message;
        if (quota.remainingTokens() == 0) {
            level = "critical";
            message = "今日额度已耗尽";
        } else if (ratio >= 0.8d) {
            level = "warning";
            message = "今日额度已接近上限";
        } else {
            return;
        }
        alerts.add(new UsageAlert(level, user.id().toString(), user.username(), scope, quota.usedTokens(),
                quota.limitTokens(), quota.remainingTokens(), quota.requestCount(), ratio, message));
    }

    protected UsageOverview overview(int days, List<String> userIds, List<UsageRankingItem> llm,
                                     List<UsageRankingItem> embedding, List<UsageAlert> alerts) {
        int normalizedDays = days <= 7 ? 7 : 30;
        List<UsageQuotaService.DailyUsageAggregate> aggregates = usageQuotaService.getDailyAggregates(userIds, normalizedDays);
        List<DailyUsagePoint> trends = new ArrayList<>(aggregates.size());
        for (UsageQuotaService.DailyUsageAggregate item : aggregates) {
            trends.add(new DailyUsagePoint(item.day(), item.chatRequestCount(), item.llmUsedTokens(),
                    item.llmRequestCount(), item.embeddingUsedTokens(), item.embeddingRequestCount()));
        }
        DailyUsagePoint today = trends.isEmpty()
                ? new DailyUsagePoint("", 0, 0, 0, 0, 0)
                : trends.get(trends.size() - 1);
        sortAlerts(alerts);
        return new UsageOverview(normalizedDays, today, List.copyOf(trends),
                List.copyOf(llm), List.copyOf(embedding), List.copyOf(alerts));
    }

    private void sortAlerts(List<UsageAlert> alerts) {
        // 沿用原看板顺序，普通预警在耗尽告警之前，同组按比率降序，相同比率保留读取顺序。
        alerts.sort(new Comparator<UsageAlert>() {
            @Override
            public int compare(UsageAlert left, UsageAlert right) {
                boolean leftCritical = left.level().equals("critical");
                boolean rightCritical = right.level().equals("critical");
                if (leftCritical != rightCritical) {
                    return leftCritical ? 1 : -1;
                }
                return Double.compare(right.usageRatio(), left.usageRatio());
            }
        });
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

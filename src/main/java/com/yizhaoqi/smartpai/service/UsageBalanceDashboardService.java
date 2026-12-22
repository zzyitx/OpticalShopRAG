package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.UserRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

public class UsageBalanceDashboardService extends UsageDashboardService {
    private static final long LOW_BALANCE_THRESHOLD = 9300L;
    private final UserTokenService userTokenService;

    public UsageBalanceDashboardService(UserRepository userRepository,
                                        UsageQuotaService usageQuotaService,
                                        UserTokenService userTokenService) {
        super(userRepository, usageQuotaService);
        this.userTokenService = userTokenService;
    }

    @Override
    public UsageOverview buildOverview(int days) {
        List<UserTokenRecord> llm = userTokenService.getTodayTopConsumers(UserTokenRecord.TokenType.LLM, RANK_LIMIT);
        List<UserTokenRecord> embedding = userTokenService.getTodayTopConsumers(UserTokenRecord.TokenType.EMBEDDING,
                RANK_LIMIT);
        List<UserTokenRecord> lowLlm = userTokenService.getLowBalanceUsers(UserTokenRecord.TokenType.LLM,
                LOW_BALANCE_THRESHOLD);
        List<UserTokenRecord> lowEmbedding = userTokenService.getLowBalanceUsers(UserTokenRecord.TokenType.EMBEDDING,
                LOW_BALANCE_THRESHOLD);

        // 仅对查用户名的 ID 去重，榜单和告警均按原始记录组装，保留重复项和先后顺序。
        List<Long> userIds = collectUniqueUserIds(List.of(llm, embedding, lowLlm, lowEmbedding));
        Map<Long, String> names = loadUsernamesByIds(userIds);
        List<UsageAlert> alerts = buildAlerts(lowLlm, lowEmbedding, names);
        List<UsageRankingItem> llmRankings = buildRankings(llm, "llm", names);
        List<UsageRankingItem> embeddingRankings = buildRankings(embedding, "embedding", names);

        // 余额模式由流水表按天汇总，不需要加载全量用户 ID。
        return overview(days, List.of(), llmRankings, embeddingRankings, alerts);
    }

    private List<Long> collectUniqueUserIds(List<List<UserTokenRecord>> groups) {
        LinkedHashSet<Long> userIds = new LinkedHashSet<>();
        for (List<UserTokenRecord> records : groups) {
            for (UserTokenRecord record : records) {
                userIds.add(Long.valueOf(record.getUserId()));
            }
        }
        return new ArrayList<>(userIds);
    }

    private Map<Long, String> loadUsernamesByIds(List<Long> userIds) {
        Map<Long, String> names = new HashMap<>();
        for (int start = 0; start < userIds.size(); start += UsageQuotaService.USER_BATCH_SIZE) {
            int end = Math.min(start + UsageQuotaService.USER_BATCH_SIZE, userIds.size());
            List<Long> batch = userIds.subList(start, end);
            for (UserRepository.UserName user : userRepository.findNamesByIdIn(batch)) {
                names.put(user.id(), user.username());
            }
        }
        return names;
    }

    private List<UsageRankingItem> buildRankings(List<UserTokenRecord> records, String scope, Map<Long, String> names) {
        List<UsageRankingItem> rankings = new ArrayList<>(records.size());
        for (UserTokenRecord item : records) {
            if (item.getAmount() > 0) {
                rankings.add(new UsageRankingItem(item.getUserId(), username(item, names), scope,
                        item.getAmount(), item.getBalanceBefore(), item.getBalanceAfter(), item.getRequestCount()));
            }
        }
        return rankings;
    }

    private List<UsageAlert> buildAlerts(List<UserTokenRecord> lowLlm, List<UserTokenRecord> lowEmbedding,
                                         Map<Long, String> names) {
        List<UsageAlert> alerts = new ArrayList<>(lowLlm.size() + lowEmbedding.size());
        for (UserTokenRecord item : lowLlm) {
            alerts.add(toAlert(item, "llm", names));
        }
        for (UserTokenRecord item : lowEmbedding) {
            alerts.add(toAlert(item, "embedding", names));
        }
        return alerts;
    }

    private UsageAlert toAlert(UserTokenRecord item, String scope, Map<Long, String> names) {
        String level;
        String message;
        if (item.getAmount() <= 0) {
            level = "critical";
            message = "剩余额度已耗尽";
        } else {
            level = "warning";
            message = "剩余额度已接近上限";
        }
        // 余额看板按变更后余额与变更前余额的比值排序，保留两位小数。
        double ratio = Math.round(item.getBalanceAfter() / (double) item.getBalanceBefore() * 100) / 100.0;
        return new UsageAlert(level, item.getUserId(), username(item, names), scope,
                item.getAmount(), item.getBalanceBefore(), item.getBalanceAfter(), item.getRequestCount(), ratio, message);
    }

    private String username(UserTokenRecord item, Map<Long, String> names) {
        return names.getOrDefault(Long.valueOf(item.getUserId()), "Unknown User");
    }
}

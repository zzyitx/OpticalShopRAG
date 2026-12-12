package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.UserRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.yizhaoqi.smartpai.model.UserTokenRecord.TokenType.EMBEDDING;
import static com.yizhaoqi.smartpai.model.UserTokenRecord.TokenType.LLM;
import static com.yizhaoqi.smartpai.service.UsageQuotaService.USER_BATCH_SIZE;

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
        var llm = userTokenService.getTodayTopConsumers(LLM, RANK_LIMIT);
        var embedding = userTokenService.getTodayTopConsumers(EMBEDDING, RANK_LIMIT);
        var lowLlm = userTokenService.getLowBalanceUsers(LLM, LOW_BALANCE_THRESHOLD);
        var lowEmbedding = userTokenService.getLowBalanceUsers(EMBEDDING, LOW_BALANCE_THRESHOLD);

        // 两个榜单与告警共用本次请求的用户名映射，保留原始记录的顺序和重复项。
        List<Long> ids = Stream.of(llm, embedding, lowLlm, lowEmbedding)
                .flatMap(List::stream).map(item -> Long.valueOf(item.getUserId())).distinct().toList();
        Map<Long, String> names = new HashMap<>();
        for (int start = 0; start < ids.size(); start += USER_BATCH_SIZE) {
            var batch = ids.subList(start, Math.min(start + USER_BATCH_SIZE, ids.size()));
            userRepository.findNamesByIdIn(batch).forEach(user -> names.put(user.id(), user.username()));
        }

        List<UsageAlert> alerts = new ArrayList<>(lowLlm.size() + lowEmbedding.size());
        lowLlm.forEach(item -> alerts.add(toAlert(item, "llm", names)));
        lowEmbedding.forEach(item -> alerts.add(toAlert(item, "embedding", names)));
        // 余额模式由流水表按天汇总，不需要加载全量用户 ID。
        return overview(days, List.of(), rankings(llm, "llm", names), rankings(embedding, "embedding", names), alerts);
    }

    private List<UsageRankingItem> rankings(List<UserTokenRecord> records, String scope, Map<Long, String> names) {
        return records.stream()
                .filter(item -> item.getAmount() > 0)
                .map(item -> new UsageRankingItem(item.getUserId(), username(item, names), scope,
                        item.getAmount(), item.getBalanceBefore(), item.getBalanceAfter(), item.getRequestCount()))
                .toList();
    }

    private UsageAlert toAlert(UserTokenRecord item, String scope, Map<Long, String> names) {
        boolean exhausted = item.getAmount() <= 0;
        double ratio = Math.round(item.getBalanceAfter() / (double) item.getBalanceBefore() * 100) / 100.0;
        return new UsageAlert(exhausted ? "critical" : "warning", item.getUserId(), username(item, names), scope,
                item.getAmount(), item.getBalanceBefore(), item.getBalanceAfter(), item.getRequestCount(), ratio,
                exhausted ? "剩余额度已耗尽" : "剩余额度已接近上限");
    }

    private String username(UserTokenRecord item, Map<Long, String> names) {
        return names.getOrDefault(Long.valueOf(item.getUserId()), "Unknown User");
    }
}

package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.UsageQuotaService.QuotaView;
import com.yizhaoqi.smartpai.service.UsageQuotaService.UserUsageSnapshot;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.yizhaoqi.smartpai.model.UserTokenRecord.TokenType.EMBEDDING;
import static com.yizhaoqi.smartpai.model.UserTokenRecord.TokenType.LLM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
class UsageDashboardQueriesTest {
    @Autowired
    private EntityManager em;
    @Autowired
    private UserRepository users;
    private final UsageQuotaService quotas = mock(UsageQuotaService.class);
    private final UserTokenService tokens = mock(UserTokenService.class);

    @Test
    void balanceRankingsAndAlertsShareOneNameLookup() {
        var first = record(createUser("first"), 500);
        var second = record(createUser("second"), 300);
        var missing = record("999999", 100);
        when(tokens.getTodayTopConsumers(LLM, 5)).thenReturn(List.of(first, second, missing));
        when(tokens.getTodayTopConsumers(EMBEDDING, 5)).thenReturn(List.of(second));
        when(tokens.getLowBalanceUsers(LLM, 9300)).thenReturn(List.of(first, missing));
        when(tokens.getLowBalanceUsers(EMBEDDING, 9300)).thenReturn(List.of(second));
        when(quotas.getDailyAggregates(List.of(), 30)).thenReturn(List.of(
                new UsageQuotaService.DailyUsageAggregate("2026-03-07", 1, 900, 3, 300, 1)));
        var stats = startCounting();

        var overview = new UsageBalanceDashboardService(users, quotas, tokens).buildOverview(14);

        assertEquals(30, overview.days());
        assertEquals(900, overview.today().llmUsedTokens());
        assertEquals(List.of("first", "second", "Unknown User"), overview.llmRankings().stream()
                .map(UsageDashboardService.UsageRankingItem::username).toList());
        assertEquals("second", overview.embeddingRankings().get(0).username());
        assertEquals(List.of("Unknown User", "second", "first"), overview.alerts().stream()
                .map(UsageDashboardService.UsageAlert::username).toList());
        assertEquals(1, stats.getPrepareStatementCount());
        assertEquals(0, stats.getEntityLoadCount());
    }

    @Test
    void emptyBalanceDashboardSkipsNameLookup() {
        var stats = startCounting();
        var overview = new UsageBalanceDashboardService(users, quotas, tokens).buildOverview(7);
        assertTrue(overview.alerts().isEmpty());
        assertEquals(0, overview.today().llmUsedTokens());
        assertEquals(0, stats.getPrepareStatementCount());
    }

    @Test
    void dailyRankingsKeepEncounterOrderOnTiesAndAlertsOutsideTopFive() {
        Map<String, UserUsageSnapshot> snapshots = new LinkedHashMap<>();
        for (int i = 0; i < 8; i++) {
            snapshots.put(createUser("u" + i), new UserUsageSnapshot("2026-03-07", 1,
                    new QuotaView(true, i == 7 ? 100 : 80, 100, i == 7 ? 0 : 20, 2),
                    new QuotaView(true, i, 100, 100 - i, 1)));
        }
        when(quotas.getSnapshots(anyList())).thenReturn(snapshots);
        var stats = startCounting();

        var overview = new UsageDashboardService(users, quotas).buildOverview(7);

        assertEquals(List.of("u7", "u0", "u1", "u2", "u3"), overview.llmRankings().stream()
                .map(UsageDashboardService.UsageRankingItem::username).toList());
        assertEquals(List.of("u7", "u6", "u5", "u4", "u3"), overview.embeddingRankings().stream()
                .map(UsageDashboardService.UsageRankingItem::username).toList());
        assertEquals(8, overview.alerts().size());
        assertEquals(1, overview.alerts().stream().filter(a -> a.level().equals("critical")).count());
        assertEquals(0, stats.getEntityLoadCount());
    }

    private Statistics startCounting() {
        em.flush();
        em.clear();
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }

    private String createUser(String name) {
        User user = new User();
        user.setUsername(name);
        user.setRole(User.Role.USER);
        user.setPassword("unused");
        return users.save(user).getId().toString();
    }

    private UserTokenRecord record(String id, long amount) {
        var item = new UserTokenRecord();
        item.setUserId(id);
        item.setAmount(amount);
        item.setBalanceBefore(1000L);
        item.setBalanceAfter(1000L - amount);
        item.setRequestCount(1L);
        return item;
    }
}

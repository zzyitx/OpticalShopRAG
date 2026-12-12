package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.model.UserTokenIncreaseStat;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UsageBalanceQuotaServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private UserTokenService userTokenService;

    private UsageBalanceQuotaService service;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        service = new UsageBalanceQuotaService(stringRedisTemplate, new UsageQuotaProperties(), userTokenService);
    }

    @Test
    void snapshotsComputedFromBatchData() {
        List<String> userIds = List.of("1", "2");
        when(userTokenService.getUserUsageCounters(anyList())).thenReturn(new UserTokenService.UserUsageCounters(
                Map.of("1", 100L, "2", 0L),
                Map.of("1", 50L, "2", 0L),
                Map.of("1", 3L),
                Map.of("2", 1L)));
        when(userTokenService.getUserDailyChatCounts(anyList(), any(LocalDate.class)))
                .thenReturn(Map.of("1", 5L));
        when(userTokenService.getUserIncreaseStats(anyList())).thenReturn(List.of(
                new UserTokenIncreaseStat("1", UserTokenRecord.TokenType.LLM, 1000L),
                new UserTokenIncreaseStat("1", UserTokenRecord.TokenType.EMBEDDING, 500L),
                new UserTokenIncreaseStat("2", UserTokenRecord.TokenType.LLM, 200L)));

        Map<String, UsageQuotaService.UserUsageSnapshot> snapshots = service.getSnapshots(userIds);

        UsageQuotaService.UserUsageSnapshot first = snapshots.get("1");
        assertEquals(5L, first.chatRequestCount());
        assertTrue(first.llm().enabled());
        // usedTokens = 总充值 - 余额
        assertEquals(900L, first.llm().usedTokens());
        assertEquals(1000L, first.llm().limitTokens());
        assertEquals(100L, first.llm().remainingTokens());
        assertEquals(3L, first.llm().requestCount());
        assertEquals(450L, first.embedding().usedTokens());

        UsageQuotaService.UserUsageSnapshot second = snapshots.get("2");
        assertEquals(0L, second.chatRequestCount());
        assertEquals(200L, second.llm().usedTokens());
        assertEquals(0L, second.llm().remainingTokens());
        assertEquals(0L, second.embedding().limitTokens());
        assertEquals(1L, second.embedding().requestCount());
    }

    @Test
    void systemUserExcludedFromCountersAndGetsDisableView() {
        when(userTokenService.getUserUsageCounters(anyList())).thenReturn(new UserTokenService.UserUsageCounters(
                Map.of("1", 10L), Map.of("1", 10L), Map.of(), Map.of()));
        when(userTokenService.getUserDailyChatCounts(anyList(), any(LocalDate.class)))
                .thenReturn(Map.of("system-init", 2L));
        when(userTokenService.getUserIncreaseStats(anyList())).thenReturn(List.of());

        Map<String, UsageQuotaService.UserUsageSnapshot> snapshots =
                service.getSnapshots(List.of("system-init", "1"));

        // system 账号不参与额度管理，不触发余额初始化
        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(userTokenService).getUserUsageCounters(captor.capture());
        assertEquals(List.of("1"), captor.getValue());

        UsageQuotaService.UserUsageSnapshot systemSnapshot = snapshots.get("system-init");
        assertEquals(2L, systemSnapshot.chatRequestCount());
        assertFalse(systemSnapshot.llm().enabled());
        assertFalse(systemSnapshot.embedding().enabled());
    }

    @Test
    void emptyInputReturnsEmptyMap() {
        assertTrue(service.getSnapshots(List.of()).isEmpty());
        assertTrue(service.getSnapshots(null).isEmpty());
    }

    @Test
    void bothQuotasDisabledSkipsRedisAndIncreaseQueries() {
        UsageQuotaProperties disabled = new UsageQuotaProperties();
        disabled.getLlm().setEnabled(false);
        disabled.getEmbedding().setEnabled(false);
        UsageBalanceQuotaService disabledService =
                new UsageBalanceQuotaService(stringRedisTemplate, disabled, userTokenService);
        when(userTokenService.getUserDailyChatCounts(anyList(), any(LocalDate.class)))
                .thenReturn(Map.of("1", 4L));

        Map<String, UsageQuotaService.UserUsageSnapshot> snapshots = disabledService.getSnapshots(List.of("1"));

        assertEquals(4L, snapshots.get("1").chatRequestCount());
        assertFalse(snapshots.get("1").llm().enabled());
        assertFalse(snapshots.get("1").embedding().enabled());
        verify(userTokenService, never()).getUserUsageCounters(anyList());
        verify(userTokenService, never()).getUserIncreaseStats(anyList());
    }
}
package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DailyQuotaReadsTest {
    @Mock private StringRedisTemplate redis;
    @Mock private ValueOperations<String, String> values;
    private final UsageQuotaProperties properties = new UsageQuotaProperties();
    private final LocalDate today = LocalDate.now();
    private UsageQuotaService service;

    @BeforeEach
    void setUp() {
        service = new UsageQuotaService(redis, properties);
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    void snapshotPreservesUserAndScopeWhenCountersAreMissingOrDisabled() {
        properties.getEmbedding().setEnabled(false);
        properties.getLlm().setDayMaxTokens(100);
        Map<String, String> data = Map.of(
                "quota:chat:requests:" + today + ":user:system-init", "4",
                "quota:llm:" + today + ":user:1", "130",
                "quota:llm:requests:" + today + ":user:1", "6",
                "quota:llm:" + today + ":user:2", "invalid",
                "quota:chat:requests:" + today + ":user:2", "3");
        when(values.multiGet(anyList())).thenAnswer(call -> {
            List<String> keys = call.getArgument(0);
            assertEquals(7, keys.size());
            return keys.stream().map(data::get).toList();
        });

        var snapshots = service.getSnapshots(List.of("1", "system-init", "2"));

        assertEquals(new UsageQuotaService.QuotaView(true, 130, 100, 0, 6), snapshots.get("1").llm());
        assertFalse(snapshots.get("1").embedding().enabled());
        assertEquals(4, snapshots.get("system-init").chatRequestCount());
        assertFalse(snapshots.get("system-init").llm().enabled());
        assertEquals(3, snapshots.get("2").chatRequestCount());
        assertEquals(100, snapshots.get("2").llm().remainingTokens());
        verify(values).multiGet(anyList());
        verify(values, never()).get(anyString());
    }

    @Test
    void historyKeepsDisabledScopesAndSkipsSystemUsers() {
        properties.getLlm().setEnabled(false);
        properties.setRetentionDays(2);
        Map<String, String> data = Map.of(
                "quota:llm:" + today.minusDays(1) + ":user:1", "17",
                "quota:chat:requests:" + today + ":user:2", "1",
                "quota:llm:requests:" + today + ":user:2", "2",
                "quota:embedding:" + today + ":user:1", "7",
                "quota:embedding:" + today + ":user:2", "4",
                "quota:embedding:requests:" + today + ":user:1", "3",
                "quota:embedding:" + today + ":user:system-init", "999");
        when(values.multiGet(anyList())).thenAnswer(call -> {
            List<String> keys = call.getArgument(0);
            return keys.stream().map(data::get).toList();
        });

        var result = service.getDailyAggregates(List.of("1", "system-init", "2"), 30);

        assertEquals(List.of(
                new UsageQuotaService.DailyUsageAggregate(today.minusDays(1).toString(), 0, 17, 0, 0, 0),
                new UsageQuotaService.DailyUsageAggregate(today.toString(), 1, 0, 2, 11, 3)), result);
        verify(values, times(2)).multiGet(anyList());
        verify(values, never()).get(anyString());
    }

    @Test
    void fiveHundredAndOneUsersNeedTwoBatchesPerDay() {
        var ids = IntStream.rangeClosed(1, 501).mapToObj(String::valueOf).toList();
        when(values.multiGet(anyList())).thenAnswer(call -> {
            List<String> keys = call.getArgument(0);
            assertTrue(keys.size() <= 2500);
            return Collections.nCopies(keys.size(), "1");
        });

        assertEquals(501, service.getDailyAggregates(ids, 1).get(0).chatRequestCount());
        assertEquals(1, service.getSnapshots(ids).get("501").embedding().requestCount());
        verify(values, times(4)).multiGet(anyList());
    }
}

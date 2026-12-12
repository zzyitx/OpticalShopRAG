package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.UserDailyChatCountRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.repository.UserTokenRecordRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static com.yizhaoqi.smartpai.model.UserTokenRecord.ChangeType.CONSUME;
import static com.yizhaoqi.smartpai.model.UserTokenRecord.ChangeType.INCREASE;
import static com.yizhaoqi.smartpai.model.UserTokenRecord.TokenType.EMBEDDING;
import static com.yizhaoqi.smartpai.model.UserTokenRecord.TokenType.LLM;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false)
@ActiveProfiles("test")
class UsageBalanceSnapshotTest {

    @Autowired
    private UserTokenRecordRepository records;

    @Autowired
    private UserDailyChatCountRepository chatCounts;

    @Autowired
    private UserRepository users;

    @Test
    void snapshotsCountSettledRequestsAcrossDaysEvenAfterRedisMigration() {
        records.saveAll(List.of(
                entry("1", LLM, INCREASE, 1000, 0, 2),
                entry("1", LLM, INCREASE, 200, 1, 1),
                entry("1", LLM, CONSUME, 120, 10, 1),
                entry("1", LLM, CONSUME, 80, 3, 0),
                entry("1", EMBEDDING, INCREASE, 500, 0, 1),
                entry("1", EMBEDDING, CONSUME, 10, 2, 0),
                entry("2", LLM, INCREASE, 300, 0, 1),
                entry("2", LLM, CONSUME, 50, 4, 0),
                entry("2", EMBEDDING, INCREASE, 500, 0, 1)));

        // 迁移后仅余额已恢复；即使某个旧请求计数从零重新累加，也不能覆盖历史流水。
        Map<String, String> cache = Map.of(
                "user:token:llm:1", "1000", "user:token:embedding:1", "490",
                "user:token:llm:2", "250", "user:token:embedding:2", "500",
                "quota:llm:requests:user:2", "1");
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.multiGet(anyList())).thenAnswer(call -> {
            List<String> keys = call.getArgument(0);
            return keys.stream().map(cache::get).toList();
        });
        UsageQuotaProperties properties = new UsageQuotaProperties();
        UserTokenService tokens = new UserTokenService(redis, properties, records, chatCounts, users);
        UsageBalanceQuotaService service = new UsageBalanceQuotaService(redis, properties, tokens);

        var snapshots = service.getSnapshots(List.of("1", "2"));

        assertEquals(13, snapshots.get("1").llm().requestCount());
        assertEquals(2, snapshots.get("1").embedding().requestCount());
        assertEquals(4, snapshots.get("2").llm().requestCount());
        assertEquals(0, snapshots.get("2").embedding().requestCount());
        assertEquals(1200, snapshots.get("1").llm().limitTokens());
        assertEquals(200, snapshots.get("1").llm().usedTokens());
        assertEquals(490, snapshots.get("1").embedding().remainingTokens());
        assertEquals(snapshots.get("1"), service.getSnapshot("1"));
    }

    private UserTokenRecord entry(String userId, UserTokenRecord.TokenType type, UserTokenRecord.ChangeType change,
                                  long amount, long requests, int daysAgo) {
        UserTokenRecord record = new UserTokenRecord();
        record.setUserId(userId);
        record.setTokenType(type);
        record.setChangeType(change);
        record.setRecordDate(LocalDate.now().minusDays(daysAgo));
        record.setAmount(amount);
        record.setRequestCount(requests);
        return record;
    }
}

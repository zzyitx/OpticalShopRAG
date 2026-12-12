package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.UserDailyChatCountRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.repository.UserTokenRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserTokenServiceTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private UserTokenRecordRepository userTokenRecordRepository;

    @Mock
    private UserDailyChatCountRepository userDailyChatCountRepository;

    @Mock
    private UserRepository userRepository;

    private UsageQuotaProperties properties;

    private UserTokenService userTokenService;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        properties = new UsageQuotaProperties();
        properties.getLlm().setInitTokens(10_000);
        properties.getEmbedding().setInitTokens(20_000);
        userTokenService = new UserTokenService(stringRedisTemplate, properties,
                userTokenRecordRepository, userDailyChatCountRepository, userRepository);
    }

    @Test
    void countersUseSingleMgetPerBatch() {
        when(valueOperations.multiGet(anyList()))
                .thenReturn(Arrays.asList("100", "200", "3", "4", "500", "600", "7", "8"));

        UserTokenService.UserUsageCounters counters = userTokenService.getUserUsageCounters(List.of("1", "2"));

        assertEquals(100L, counters.llmBalances().get("1"));
        assertEquals(200L, counters.embeddingBalances().get("1"));
        assertEquals(3L, counters.llmRequestCounts().get("1"));
        assertEquals(4L, counters.embeddingRequestCounts().get("1"));
        assertEquals(500L, counters.llmBalances().get("2"));
        assertEquals(8L, counters.embeddingRequestCounts().get("2"));
        verify(valueOperations, times(1)).multiGet(anyList());
        verify(valueOperations, never()).get(anyString());
    }

    @Test
    void missingBalanceInitializesViaSetnxAndRecordsGift() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, null, null, null));
        when(valueOperations.setIfAbsent(anyString(), anyString())).thenReturn(true);
        when(userRepository.findById(1L)).thenReturn(Optional.empty());
        when(userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(anyString(), any(), any()))
                .thenReturn(0L);

        UserTokenService.UserUsageCounters counters = userTokenService.getUserUsageCounters(List.of("1"));

        assertEquals(10_000L, counters.llmBalances().get("1"));
        assertEquals(20_000L, counters.embeddingBalances().get("1"));
        verify(valueOperations, times(2)).setIfAbsent(anyString(), anyString());
        // LLM + Embedding 各一条"注册赠送"
        verify(userTokenRecordRepository, times(2)).save(any());
    }

    @Test
    void setnxLoserReadsWinnerValueWithoutRecordingGift() {
        when(valueOperations.get(anyString())).thenReturn(null).thenReturn("777");
        when(valueOperations.setIfAbsent(anyString(), anyString())).thenReturn(false);
        when(userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(anyString(), any(), any()))
                .thenReturn(0L);

        Long balance = userTokenService.getLlmTokenBalance("1");

        assertEquals(777L, balance);
        verify(userTokenRecordRepository, never()).save(any());
    }

    @Test
    void ledgerExistsRestoresBalanceWithoutNewGift() {
        // 已有充值/消费流水的账号丢失余额键：按账本恢复，不再重复赠送
        when(valueOperations.get(anyString())).thenReturn(null);
        when(userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(
                "1", UserTokenRecord.TokenType.LLM, UserTokenRecord.ChangeType.INCREASE)).thenReturn(1000L);
        when(userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(
                "1", UserTokenRecord.TokenType.LLM, UserTokenRecord.ChangeType.CONSUME)).thenReturn(300L);
        when(valueOperations.setIfAbsent(anyString(), anyString())).thenReturn(true);

        Long balance = userTokenService.getLlmTokenBalance("1");

        assertEquals(700L, balance);
        verify(valueOperations).setIfAbsent(anyString(), eq("700"));
        verify(userTokenRecordRepository, never()).save(any());
    }

    @Test
    void giftWriteFailureCompensatesBalanceKey() {
        when(valueOperations.get(anyString())).thenReturn(null);
        when(userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(anyString(), any(), any()))
                .thenReturn(0L);
        when(valueOperations.setIfAbsent(anyString(), anyString())).thenReturn(true);
        when(userTokenRecordRepository.save(any())).thenThrow(new RuntimeException("db down"));

        assertThrows(RuntimeException.class, () -> userTokenService.getLlmTokenBalance("1"));

        // 写账失败必须删键补偿，避免有余额无流水
        verify(stringRedisTemplate).delete(anyString());
    }

    @Test
    void disabledQuotaSkipsBalanceInitialization() {
        properties.getLlm().setEnabled(false);
        properties.getEmbedding().setEnabled(false);
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, null, null, null));

        UserTokenService.UserUsageCounters counters = userTokenService.getUserUsageCounters(List.of("1"));

        assertEquals(0L, counters.llmBalances().get("1"));
        assertEquals(0L, counters.embeddingBalances().get("1"));
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString());
        verify(userTokenRecordRepository, never()).save(any());
    }

    @Test
    void largeUserListIsSplitIntoBatches() {
        List<String> userIds = IntStream.rangeClosed(1, 1200).mapToObj(String::valueOf).toList();
        when(valueOperations.multiGet(anyList())).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(0);
            return Collections.nCopies(keys.size(), "1");
        });

        UserTokenService.UserUsageCounters counters = userTokenService.getUserUsageCounters(userIds);

        assertEquals(1200, counters.llmBalances().size());
        // 500 + 500 + 200 三批
        verify(valueOperations, times(3)).multiGet(anyList());
    }
}
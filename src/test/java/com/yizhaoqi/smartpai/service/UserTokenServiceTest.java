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
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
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
    void missingBalancePreviewDoesNotIssueGiftOrWriteRedis() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, null, null, null));
        UserTokenService.UserUsageCounters counters = userTokenService.getUserUsageCounters(List.of("1"));
        assertEquals(10_000L, counters.llmBalances().get("1"));
        assertEquals(20_000L, counters.embeddingBalances().get("1"));
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString());
        verify(userTokenRecordRepository, never()).save(any());
    }

    @Test
    void rechecksLedgerUnderAccountLockBeforeIssuingGift() {
        when(userTokenRecordRepository.balance("1", UserTokenRecord.TokenType.LLM)).thenReturn(null, 777L);
        assertEquals(777L, userTokenService.getLlmTokenBalance("1"));
        verify(userRepository).findForUpdateById(1L);
        verify(userTokenRecordRepository, never()).save(any());
    }

    @Test
    void ordinaryBalanceReadDoesNotLockOrConsultRedis() {
        when(userTokenRecordRepository.balance("1", UserTokenRecord.TokenType.LLM)).thenReturn(700L);
        assertEquals(700L, userTokenService.getLlmTokenBalance("1"));
        verify(valueOperations, never()).get(anyString());
        verify(userRepository, never()).findForUpdateById(any());
        verify(userTokenRecordRepository).balance("1", UserTokenRecord.TokenType.LLM);
        verify(userTokenRecordRepository, never()).save(any());
    }

    @Test
    void giftWriteFailureDoesNotPublishAnUncommittedBalance() {
        when(userTokenRecordRepository.balance("1", UserTokenRecord.TokenType.LLM)).thenReturn(null);
        when(userTokenRecordRepository.save(any())).thenThrow(new RuntimeException("db down"));
        assertThrows(RuntimeException.class, () -> userTokenService.getLlmTokenBalance("1"));
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString());
        verify(stringRedisTemplate, never()).delete(anyString());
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
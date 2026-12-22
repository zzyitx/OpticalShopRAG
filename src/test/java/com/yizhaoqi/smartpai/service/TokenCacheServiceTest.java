package com.yizhaoqi.smartpai.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TokenCacheServiceTest {

    @Mock
    private RedisTemplate<String, Object> redisTemplate;

    @Mock
    private ValueOperations<String, Object> valueOperations;

    @Mock
    private SetOperations<String, Object> setOperations;

    @InjectMocks
    private TokenCacheService tokenCacheService;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        ReflectionTestUtils.setField(tokenCacheService, "localCacheTtlMs", 30_000L);
    }

    @Test
    void warmCacheHitSkipsRemoteRoundTrip() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, Map.of("userId", "1")));

        assertTrue(tokenCacheService.isTokenValid("t1"));
        assertTrue(tokenCacheService.isTokenValid("t1"));

        verify(valueOperations, times(1)).multiGet(anyList());
    }

    @Test
    void blacklistedTokenRejected() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(123L, Map.of("userId", "1")));

        assertFalse(tokenCacheService.isTokenValid("t1"));
    }

    @Test
    void missingTokenRejected() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, null));

        assertFalse(tokenCacheService.isTokenValid("t1"));
    }

    @Test
    void blacklistInvalidatesLocalCacheEvenWhenRedisFails() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, Map.of("userId", "1")));
        assertTrue(tokenCacheService.isTokenValid("t1"));

        doThrow(new RuntimeException("tunnel down"))
                .when(valueOperations).set(anyString(), any(), anyLong(), any());
        // 远端撤销失败必须上抛（登出接口据此返回失败），但本地仍立即拒绝
        assertThrows(IllegalStateException.class,
                () -> tokenCacheService.blacklistToken("t1", System.currentTimeMillis() + 60_000));

        assertFalse(tokenCacheService.isTokenValid("t1"));
        verify(valueOperations, times(1)).multiGet(anyList());
    }

    @Test
    void authoritativeCheckBypassesLocalCache() {
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, Map.of("userId", "1")));
        assertTrue(tokenCacheService.isTokenValid("t1"));

        assertTrue(tokenCacheService.isTokenValidAuthoritative("t1"));
        verify(valueOperations, times(2)).multiGet(anyList());
    }

    @Test
    void bulkLogoutPreservesOtherUsersRevocationMarkers() {
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members(anyString())).thenReturn(null);
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, Map.of("userId", "1")));
        assertTrue(tokenCacheService.isTokenValid("t2"));
        tokenCacheService.blacklistToken("t2", System.currentTimeMillis() + 60_000);

        tokenCacheService.removeAllUserTokens("1");

        // 其他用户的撤销标记不得被批量登出清掉
        assertFalse(tokenCacheService.isTokenValid("t2"));
        verify(valueOperations, times(1)).multiGet(anyList());
    }

    @Test
    void remoteRemoveFailurePropagates() {
        when(redisTemplate.delete(anyString())).thenThrow(new RuntimeException("tunnel down"));
        assertThrows(IllegalStateException.class, () -> tokenCacheService.removeToken("t1", "1"));
        // 本地撤销标记已先写入
        assertFalse(tokenCacheService.isTokenValid("t1"));
    }

    @Test
    void revocationDuringRemoteCheckIsNotResurrected() {
        // 模拟高延迟在途校验：远程读取期间另一线程拉黑了该 token
        when(valueOperations.multiGet(anyList())).thenAnswer(invocation -> {
            tokenCacheService.blacklistToken("t1", System.currentTimeMillis() + 60_000);
            return Arrays.asList(null, Map.of("userId", "1"));
        });

        assertFalse(tokenCacheService.isTokenValid("t1"));
        // 撤销标记保留期内不得回填缓存
        assertFalse(tokenCacheService.isTokenValid("t1"));
        verify(valueOperations, times(1)).multiGet(anyList());
    }

    @Test
    void bulkLogoutDuringRemoteCheckSkipsCacheWriteBack() {
        when(redisTemplate.opsForSet()).thenReturn(setOperations);
        when(setOperations.members(anyString())).thenReturn(null);
        when(valueOperations.multiGet(anyList())).thenAnswer(invocation -> {
            tokenCacheService.removeAllUserTokens("1");
            return Arrays.asList(null, Map.of("userId", "1"));
        });

        // 在途校验的远程结论仍可用，但不得写入本地缓存
        assertTrue(tokenCacheService.isTokenValid("t1"));
        assertTrue(tokenCacheService.isTokenValid("t1"));
        verify(valueOperations, times(2)).multiGet(anyList());
    }

    @Test
    void disabledCacheAlwaysChecksRemotely() {
        ReflectionTestUtils.setField(tokenCacheService, "localCacheTtlMs", 0L);
        when(valueOperations.multiGet(anyList())).thenReturn(Arrays.asList(null, Map.of("userId", "1")));

        assertTrue(tokenCacheService.isTokenValid("t1"));
        assertTrue(tokenCacheService.isTokenValid("t1"));
        verify(valueOperations, times(2)).multiGet(anyList());
    }
}
package com.yizhaoqi.smartpai.utils;

import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.TokenCacheService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * JWT Token刷新机制测试
 */
@ExtendWith(MockitoExtension.class)
public class JwtUtilsRefreshTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private TokenCacheService tokenCacheService;

    @InjectMocks
    private JwtUtils jwtUtils;

    private User testUser;
    private String testSecretKey = "dGVzdC1zZWNyZXQta2V5LWZvci1qd3QtdG9rZW4tZ2VuZXJhdGlvbi1hbmQtdmVyaWZpY2F0aW9u"; // Base64编码

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(jwtUtils, "secretKeyBase64", testSecretKey);
        
        testUser = new User();
        testUser.setId(1L);
        testUser.setUsername("testuser");
        testUser.setRole(User.Role.USER);
        testUser.setOrgTags("org1,org2");
        testUser.setPrimaryOrg("org1");

        // Mock用户仓库行为 (使用lenient模式避免不必要的stubbing警告)
        lenient().when(userRepository.findByUsername("testuser")).thenReturn(Optional.of(testUser));
        lenient().when(tokenCacheService.isTokenValid(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        lenient().when(tokenCacheService.isTokenValidAuthoritative(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
    }

    @Test
    void testRefreshDeniedWhenSessionRevoked() {
        // 续签必须以权威会话状态为准：本地缓存有效但远端已撤销时不得颁发新令牌
        when(tokenCacheService.isTokenValidAuthoritative(org.mockito.ArgumentMatchers.anyString())).thenReturn(false);
        String originalToken = jwtUtils.generateToken("testuser");

        assertNull(jwtUtils.refreshToken(originalToken));
    }

    @Test
    void freshTokenCarriesUserClaimsAndDoesNotNeedRefresh() {
        String token = jwtUtils.generateToken("testuser");

        assertTrue(jwtUtils.validateToken(token));
        assertFalse(jwtUtils.shouldRefreshToken(token));
        assertFalse(jwtUtils.canRefreshExpiredToken(token));
        assertEquals("testuser", jwtUtils.extractUsernameFromToken(token));
        assertEquals("USER", jwtUtils.extractRoleFromToken(token));
        assertEquals("org1,org2", jwtUtils.extractOrgTagsFromToken(token));
        assertEquals("org1", jwtUtils.extractPrimaryOrgFromToken(token));
    }

    @Test
    void testRefreshToken() {
        String originalToken = jwtUtils.generateToken("testuser");
        assertNotNull(originalToken);

        String refreshedToken = jwtUtils.refreshToken(originalToken);
        assertNotNull(refreshedToken);

        assertTrue(jwtUtils.validateToken(refreshedToken));

        String username = jwtUtils.extractUsernameFromToken(refreshedToken);
        assertEquals("testuser", username);

        // 续签按会话 ID 轮换，同一秒签发也必须淘汰旧会话。
        String oldId = jwtUtils.extractTokenIdFromToken(originalToken);
        String newId = jwtUtils.extractTokenIdFromToken(refreshedToken);
        assertNotNull(oldId);
        assertNotNull(newId);
        assertNotEquals(oldId, newId);
        verify(tokenCacheService).blacklistToken(eq(oldId), anyLong());
    }

    @Test
    void testRefreshTokenWithInvalidToken() {
        // 测试使用无效token刷新（这个测试不需要mock，因为不会查询数据库）
        String invalidToken = "invalid.token.here";
        String refreshedToken = jwtUtils.refreshToken(invalidToken);
        assertNull(refreshedToken);
    }
}

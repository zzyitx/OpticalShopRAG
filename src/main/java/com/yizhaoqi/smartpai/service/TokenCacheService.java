package com.yizhaoqi.smartpai.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Token缓存服务
 * 基于Redis实现JWT token的状态管理
 */
@Service
public class TokenCacheService {
    
    private static final Logger logger = LoggerFactory.getLogger(TokenCacheService.class);
    
    @Autowired
    private RedisTemplate<String, Object> redisTemplate;
    
    // Redis key前缀
    private static final String TOKEN_PREFIX = "jwt:valid:";
    private static final String USER_TOKENS_PREFIX = "jwt:user:";
    private static final String REFRESH_PREFIX = "jwt:refresh:";
    private static final String BLACKLIST_PREFIX = "jwt:blacklist:";

    // 远端 Redis 走 SSH 隧道时单次往返可达数百毫秒，而每个请求鉴权都要查黑名单+存在性；
    // 本地缓存"有效"结论一小段时间，把鉴权的远程往返降为每 token 每 TTL 一次（ miss 时合并为一次 MGET）。
    // 撤销（拉黑/登出）先写本地撤销标记再操作远端，且标记保留 TTL+宽限期，
    // 防止高延迟下"在途校验拿到旧结论后回填缓存"导致已撤销 token 复活。
    // 多实例部署时跨实例撤销仍有最长 TTL 的延迟，生产环境应配置为 0 关闭或改用失效广播。
    @Value("${app.auth.token-local-cache-ttl-ms:30000}")
    private long localCacheTtlMs;

    private static final long REVOCATION_SLACK_MS = 5_000L;
    private static final int MAX_LOCAL_ENTRIES = 10_000;
    private final ConcurrentHashMap<String, LocalTokenState> localValidity = new ConcurrentHashMap<>();
    // 批量登出无法逐 token 打标记，用版本号让所有在途校验放弃回填
    private final AtomicLong revocationGeneration = new AtomicLong();

    /**
     * 本地 Token 校验缓存条目：同时记录正向有效截止时间与撤销保护截止时间。
     */
    private static class LocalTokenState {

        /** 正向校验结果有效的截止时间戳（毫秒），0 表示无有效缓存 */
        private final long validUntil;

        /** 撤销保护截止时间戳（毫秒），在此之前禁止回填有效缓存，0 表示未标记撤销 */
        private final long revokedUntil;

        private LocalTokenState(long validUntil, long revokedUntil) {
            this.validUntil = validUntil;
            this.revokedUntil = revokedUntil;
        }

        private long getRevokedUntil() {
            return revokedUntil;
        }

        private boolean isRevokedAt(long now) {
            return now < revokedUntil;
        }

        private boolean isValidAt(long now) {
            return now < validUntil;
        }

        private boolean isExpiredAt(long now) {
            return validUntil <= now && revokedUntil <= now;
        }

        private boolean isPositiveOnly() {
            return revokedUntil == 0L && validUntil > 0L;
        }
    }
    
    /**
     * 缓存有效token信息
     */
    public void cacheToken(String tokenId, String userId, String username, long expireTimeMs) {
        try {
            String key = TOKEN_PREFIX + tokenId;
            Map<String, Object> tokenInfo = new HashMap<>();
            tokenInfo.put("userId", userId);
            tokenInfo.put("username", username);
            tokenInfo.put("expireTime", expireTimeMs);
            
            // 计算Redis过期时间：覆盖 JWT 过期后的 10 分钟续签宽限期，保证宽限期内权威校验仍有会话记录
            long ttlSeconds = (expireTimeMs - System.currentTimeMillis()) / 1000 + 660;
            
            redisTemplate.opsForValue().set(key, tokenInfo, ttlSeconds, TimeUnit.SECONDS);
            
            // 同时添加到用户token集合中
            addTokenToUser(userId, tokenId, expireTimeMs);
            
            logger.debug("Token cached: {} for user: {}", tokenId, username);
        } catch (Exception e) {
            logger.error("Failed to cache token: {}", tokenId, e);
        }
    }
    
    /**
     * 缓存refresh token
     */
    public void cacheRefreshToken(String refreshTokenId, String userId, String tokenId, long expireTimeMs) {
        try {
            String key = REFRESH_PREFIX + refreshTokenId;
            Map<String, Object> refreshInfo = new HashMap<>();
            refreshInfo.put("userId", userId);
            refreshInfo.put("tokenId", tokenId);
            refreshInfo.put("expireTime", expireTimeMs);
            
            long ttlSeconds = (expireTimeMs - System.currentTimeMillis()) / 1000;
            redisTemplate.opsForValue().set(key, refreshInfo, ttlSeconds, TimeUnit.SECONDS);
            
            logger.debug("Refresh token cached: {} for user: {}", refreshTokenId, userId);
        } catch (Exception e) {
            logger.error("Failed to cache refresh token: {}", refreshTokenId, e);
        }
    }
    
    /**
     * 验证token是否有效（未被拉黑且存在于缓存中）
     */
    public boolean isTokenValid(String tokenId) {
        try {
            long now = System.currentTimeMillis();
            Boolean localResult = checkLocalCache(tokenId, now);
            if (localResult != null) {
                return localResult;
            }

            long generationBeforeCheck = revocationGeneration.get();
            boolean validInRedis = remoteCheck(tokenId);
            if (!validInRedis) {
                return false;
            }

            if (localCacheTtlMs > 0) {
                return writeBackValidCacheIfNotRevoked(tokenId, generationBeforeCheck);
            }
            return true;
        } catch (Exception e) {
            logger.error("Failed to check token validity: {}", tokenId, e);
            return false;
        }
    }

    /**
     * 查询本地缓存：命中有效返回 true，命中撤销标记返回 false，未命中或已过期返回 null。
     */
    private Boolean checkLocalCache(String tokenId, long now) {
        if (localCacheTtlMs <= 0) {
            return null;
        }
        LocalTokenState cached = localValidity.get(tokenId);
        if (cached == null) {
            return null;
        }
        if (cached.isRevokedAt(now)) {
            return Boolean.FALSE;
        }
        if (cached.isValidAt(now)) {
            return Boolean.TRUE;
        }
        return null;
    }

    /**
     * 回填远端校验结果时，若命中该 Token 的撤销标记，则拒绝本次请求。
     * 若仅批量登出的版本号发生变化，则跳过回填，本次校验仍沿用远端结果。
     */
    private boolean writeBackValidCacheIfNotRevoked(String tokenId, long generationBeforeCheck) {
        long checkedAt = System.currentTimeMillis();
        LocalTokenState updated = localValidity.compute(tokenId, (key, current) ->
                mergeValidCacheEntry(current, checkedAt, generationBeforeCheck)
        );
        if (updated != null && updated.isRevokedAt(checkedAt)) {
            // 远端校验期间该 token 已被撤销，旧的远端结论已失效
            return false;
        }
        return true;
    }

    private LocalTokenState mergeValidCacheEntry(LocalTokenState current,
                                                 long checkedAt,
                                                 long generationBeforeCheck) {
        // 远端校验期间发生批量登出：放弃回填，避免已撤销 token 复活
        if (revocationGeneration.get() != generationBeforeCheck) {
            return current;
        }
        // 远端校验期间该 token 被拉黑或登出：保留撤销标记
        if (current != null && current.isRevokedAt(checkedAt)) {
            return current;
        }
        if (current == null && localValidity.size() >= MAX_LOCAL_ENTRIES) {
            purgeExpiredEntries();
            if (localValidity.size() >= MAX_LOCAL_ENTRIES) {
                return null;
            }
        }
        long existingRevokedUntil = current == null ? 0L : current.getRevokedUntil();
        return new LocalTokenState(checkedAt + localCacheTtlMs, existingRevokedUntil);
    }

    /**
     * 权威校验：只读远端 Redis，不读不写本地缓存。
     * 续签等会颁发新长效令牌的流程必须走这里，避免基于本地旧结论给已撤销会话续命。
     */
    public boolean isTokenValidAuthoritative(String tokenId) {
        try {
            return remoteCheck(tokenId);
        } catch (Exception e) {
            logger.error("Failed authoritative token check: {}", tokenId, e);
            return false;
        }
    }

    /**
     * 合并检查黑名单与有效令牌键，单次 MGET 完成远端校验。
     */
    private boolean remoteCheck(String tokenId) {
        List<String> keys = List.of(BLACKLIST_PREFIX + tokenId, TOKEN_PREFIX + tokenId);
        List<Object> values = redisTemplate.opsForValue().multiGet(keys);
        if (values == null || values.size() < 2) {
            return false;
        }
        Object blacklistValue = values.get(0);
        Object validTokenValue = values.get(1);
        if (blacklistValue != null) {
            return false;
        }
        return validTokenValue != null;
    }

    private void purgeExpiredEntries() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, LocalTokenState> entry : localValidity.entrySet()) {
            LocalTokenState state = entry.getValue();
            if (state.isExpiredAt(now)) {
                localValidity.remove(entry.getKey(), state);
            }
        }
    }

    private void evictPositiveOnlyEntries() {
        for (Map.Entry<String, LocalTokenState> entry : localValidity.entrySet()) {
            LocalTokenState state = entry.getValue();
            if (state.isPositiveOnly()) {
                localValidity.remove(entry.getKey(), state);
            }
        }
    }

    /**
     * 先于远端操作打本地撤销标记：即使远端 Redis 抖动抛异常，本实例也立即拒绝该 token；
     * 标记保留 TTL + 宽限期，覆盖在途校验的回填窗口。
     */
    private void markLocallyRevoked(String tokenId) {
        if (localCacheTtlMs <= 0) {
            return;
        }
        long revokedUntil = System.currentTimeMillis() + localCacheTtlMs + REVOCATION_SLACK_MS;
        localValidity.compute(tokenId, (key, current) -> mergeRevokedCacheEntry(current, revokedUntil));
    }

    private LocalTokenState mergeRevokedCacheEntry(LocalTokenState current, long revokedUntil) {
        if (current == null && localValidity.size() >= MAX_LOCAL_ENTRIES) {
            purgeExpiredEntries();
            // 撤销标记不可丢弃：满载时优先清理只含正向结论的条目（其代价仅是重新远端校验）
            if (localValidity.size() >= MAX_LOCAL_ENTRIES) {
                evictPositiveOnlyEntries();
            }
        }
        long existingRevokedUntil = current == null ? 0L : current.getRevokedUntil();
        long mergedRevokedUntil = Math.max(revokedUntil, existingRevokedUntil);
        return new LocalTokenState(0L, mergedRevokedUntil);
    }

    /**
     * 批量登出时清空全部正向有效缓存，但保留其他用户的本地撤销标记。
     */
    private void clearPositiveLocalCache() {
        for (String tokenId : localValidity.keySet()) {
            localValidity.computeIfPresent(tokenId, (key, state) ->
                    new LocalTokenState(0L, state.getRevokedUntil())
            );
        }
    }
    
    /**
     * 从缓存中获取token信息
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getTokenInfo(String tokenId) {
        try {
            String key = TOKEN_PREFIX + tokenId;
            Object tokenInfo = redisTemplate.opsForValue().get(key);
            return tokenInfo != null ? (Map<String, Object>) tokenInfo : null;
        } catch (Exception e) {
            logger.error("Failed to get token info: {}", tokenId, e);
            return null;
        }
    }
    
    /**
     * 验证refresh token是否有效
     */
    public boolean isRefreshTokenValid(String refreshTokenId) {
        try {
            String key = REFRESH_PREFIX + refreshTokenId;
            return Boolean.TRUE.equals(redisTemplate.hasKey(key));
        } catch (Exception e) {
            logger.error("Failed to check refresh token validity: {}", refreshTokenId, e);
            return false;
        }
    }
    
    /**
     * 获取refresh token信息
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getRefreshTokenInfo(String refreshTokenId) {
        try {
            String key = REFRESH_PREFIX + refreshTokenId;
            Object refreshInfo = redisTemplate.opsForValue().get(key);
            return refreshInfo != null ? (Map<String, Object>) refreshInfo : null;
        } catch (Exception e) {
            logger.error("Failed to get refresh token info: {}", refreshTokenId, e);
            return null;
        }
    }
    
    /**
     * 将token加入黑名单（主动失效）
     */
    public void blacklistToken(String tokenId, long expireTimeMs) {
        markLocallyRevoked(tokenId);
        try {
            String key = BLACKLIST_PREFIX + tokenId;
            long ttlSeconds = Math.max((expireTimeMs - System.currentTimeMillis()) / 1000, 0);

            if (ttlSeconds > 0) {
                redisTemplate.opsForValue().set(key, System.currentTimeMillis(), ttlSeconds, TimeUnit.SECONDS);
                logger.debug("Token blacklisted: {}", tokenId);
            }
        } catch (Exception e) {
            // 远端撤销失败必须上抛：调用方（登出/续签轮换）不能把失败当成功
            logger.error("Failed to blacklist token: {}", tokenId, e);
            throw new IllegalStateException("远端撤销失败: " + tokenId, e);
        }
    }
    
    /**
     * 检查token是否在黑名单中
     */
    public boolean isTokenBlacklisted(String tokenId) {
        try {
            String key = BLACKLIST_PREFIX + tokenId;
            return Boolean.TRUE.equals(redisTemplate.hasKey(key));
        } catch (Exception e) {
            logger.error("Failed to check token blacklist: {}", tokenId, e);
            return false;
        }
    }
    
    /**
     * 移除token缓存
     */
    public void removeToken(String tokenId, String userId) {
        markLocallyRevoked(tokenId);
        try {
            // 从有效token缓存中移除
            redisTemplate.delete(TOKEN_PREFIX + tokenId);

            // 从用户token集合中移除
            if (userId != null) {
                removeTokenFromUser(userId, tokenId);
            }

            logger.debug("Token removed from cache: {}", tokenId);
        } catch (Exception e) {
            // 远端撤销失败必须上抛，登出接口据此返回失败而非假成功
            logger.error("Failed to remove token: {}", tokenId, e);
            throw new IllegalStateException("远端撤销失败: " + tokenId, e);
        }
    }
    
    /**
     * 移除用户的所有token（批量登出）
     */
    public void removeAllUserTokens(String userId) {
        // 版本号递增让所有在途校验放弃回填；只清零正向有效结论，保留其他用户的撤销标记
        revocationGeneration.incrementAndGet();
        clearPositiveLocalCache();
        try {
            String userTokenKey = USER_TOKENS_PREFIX + userId + ":tokens";
            Set<Object> tokenIds = redisTemplate.opsForSet().members(userTokenKey);

            if (tokenIds != null && !tokenIds.isEmpty()) {
                for (Object tokenId : tokenIds) {
                    removeToken(tokenId.toString(), null);
                }
            }

            // 清空用户token集合
            redisTemplate.delete(userTokenKey);

            logger.info("All tokens removed for user: {}", userId);
        } catch (Exception e) {
            logger.error("Failed to remove all user tokens: {}", userId, e);
            throw new IllegalStateException("远端批量撤销失败: " + userId, e);
        }
    }
    
    /**
     * 添加token到用户集合
     */
    private void addTokenToUser(String userId, String tokenId, long expireTimeMs) {
        try {
            String key = USER_TOKENS_PREFIX + userId + ":tokens";
            redisTemplate.opsForSet().add(key, tokenId);
            
            // 设置过期时间
            long ttlSeconds = (expireTimeMs - System.currentTimeMillis()) / 1000 + 300;
            redisTemplate.expire(key, Duration.ofSeconds(ttlSeconds));
        } catch (Exception e) {
            logger.error("Failed to add token to user set: {} - {}", userId, tokenId, e);
        }
    }
    
    /**
     * 从用户集合中移除token
     */
    private void removeTokenFromUser(String userId, String tokenId) {
        try {
            String key = USER_TOKENS_PREFIX + userId + ":tokens";
            redisTemplate.opsForSet().remove(key, tokenId);
        } catch (Exception e) {
            logger.error("Failed to remove token from user set: {} - {}", userId, tokenId, e);
        }
    }
    
    /**
     * 获取用户的活跃token数量
     */
    public long getUserActiveTokenCount(String userId) {
        try {
            String key = USER_TOKENS_PREFIX + userId + ":tokens";
            Long count = redisTemplate.opsForSet().size(key);
            return count != null ? count : 0;
        } catch (Exception e) {
            logger.error("Failed to get user active token count: {}", userId, e);
            return 0;
        }
    }
}

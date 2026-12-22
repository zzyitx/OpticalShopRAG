package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.UsageQuotaProperties;
import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.DailyReqCountStat;
import com.yizhaoqi.smartpai.model.DailyUsageStat;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.model.UserDailyChatCount;
import com.yizhaoqi.smartpai.model.UserTokenIncreaseStat;
import com.yizhaoqi.smartpai.model.UserTokenRecord;
import com.yizhaoqi.smartpai.repository.UserDailyChatCountRepository;
import com.yizhaoqi.smartpai.repository.UserTokenRecordRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import io.micrometer.common.util.StringUtils;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 用户 Token 管理服务
 * 负责管理用户的全局可用 Token（LLM Token 和 Embedding Token）
 *
 * @author YiHui
 * @date 2026/3/18
 */
@Slf4j
@Service
public class UserTokenService {

    private static final Logger logger = LoggerFactory.getLogger(UserTokenService.class);

    /**
     * Redis Key 前缀：user:token:llm:{userId}
     */
    private static final String LLM_TOKEN_KEY_PREFIX = "user:token:llm:";

    /**
     * Redis Key 前缀：user:token:embedding:{userId}
     */
    private static final String EMBEDDING_TOKEN_KEY_PREFIX = "user:token:embedding:";

    // 每个用户按 LLM 余额、Embedding 余额、LLM 请求数、Embedding 请求数排列。
    private static final int KEYS_PER_USER = 4;

    private final StringRedisTemplate stringRedisTemplate;

    private final UsageQuotaProperties usageQuotaProperties;

    private final UserTokenRecordRepository userTokenRecordRepository;

    private final UserDailyChatCountRepository userDailyChatCountRepository;

    private final UserRepository userRepository;

    public UserTokenService(StringRedisTemplate stringRedisTemplate,
                            UsageQuotaProperties usageQuotaProperties,
                            UserTokenRecordRepository userTokenRecordRepository,
                            UserDailyChatCountRepository userDailyChatCountRepository,
                            UserRepository userRepository) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.usageQuotaProperties = usageQuotaProperties;
        this.userTokenRecordRepository = userTokenRecordRepository;
        this.userDailyChatCountRepository = userDailyChatCountRepository;
        this.userRepository = userRepository;
    }

    /**
     * 获取用户的 LLM Token 余额
     *
     * @param userId 用户 ID
     * @return LLM Token 余额
     */
    public Long getLlmTokenBalance(String userId) {
        String key = buildLlmTokenKey(userId);
        String value = stringRedisTemplate.opsForValue().get(key);
        if (StringUtils.isBlank(value)) {
            return initOrRestoreBalance(userId, UserTokenRecord.TokenType.LLM, key, usageQuotaProperties.getLlm());
        }
        return parseCounter(value);
    }

    /**
     * 获取用户的 Embedding Token 余额
     *
     * @param userId 用户 ID
     * @return Embedding Token 余额
     */
    public Long getEmbeddingTokenBalance(String userId) {
        String key = buildEmbeddingTokenKey(userId);
        String value = stringRedisTemplate.opsForValue().get(key);
        if (StringUtils.isBlank(value)) {
            return initOrRestoreBalance(userId, UserTokenRecord.TokenType.EMBEDDING, key, usageQuotaProperties.getEmbedding());
        }
        return parseCounter(value);
    }

    /**
     * 余额键缺失时的初始化/恢复：以 MySQL 账本为持久幂等标识。
     * 无账本才首次赠送（SETNX 防并发 + 写账失败删键补偿）；
     * 有账本说明键丢失，按 充值-消费 恢复余额，不再重复赠送。
     */
    private long initOrRestoreBalance(String userId, UserTokenRecord.TokenType tokenType,
                                      String key, UsageQuotaProperties.DailyTokenQuota quota) {
        long increase = userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(
                userId, tokenType, UserTokenRecord.ChangeType.INCREASE);
        long consume = userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(
                userId, tokenType, UserTokenRecord.ChangeType.CONSUME);

        if (increase == 0 && consume == 0) {
            return grantInitialBalanceIfAbsent(userId, tokenType, key, quota);
        }
        return restoreBalanceFromLedger(userId, tokenType, key, increase, consume);
    }

    private long grantInitialBalanceIfAbsent(String userId, UserTokenRecord.TokenType tokenType,
                                             String key, UsageQuotaProperties.DailyTokenQuota quota) {
        long initToken = resolveInitToken(userId, quota);
        // 只有成功创建余额键的请求可以写赠送流水，其他并发请求直接读取已有余额。
        Boolean created = stringRedisTemplate.opsForValue().setIfAbsent(key, String.valueOf(initToken));
        if (!Boolean.TRUE.equals(created)) {
            return parseCounter(stringRedisTemplate.opsForValue().get(key));
        }
        try {
            recordTokenIncreaseOrThrow(userId, tokenType, initToken, 0L, initToken, "注册赠送", null);
        } catch (RuntimeException e) {
            // 写账失败时删除余额键，让下次请求重新赠送，避免有余额无流水。
            stringRedisTemplate.delete(key);
            throw e;
        }
        return initToken;
    }

    private long restoreBalanceFromLedger(String userId, UserTokenRecord.TokenType tokenType,
                                           String key, long increase, long consume) {
        // 恢复缓存不再写赠送流水，也不能覆盖其他请求已恢复并扣减的余额。
        long restored = Math.max(increase - consume, 0);
        Boolean created = stringRedisTemplate.opsForValue().setIfAbsent(key, String.valueOf(restored));
        if (Boolean.TRUE.equals(created)) {
            logger.info("按账本恢复 Token 余额：userId={}, type={}, balance={}", userId, tokenType, restored);
            return restored;
        }
        return parseCounter(stringRedisTemplate.opsForValue().get(key));
    }

    /**
     * 消耗用户的 LLM Token
     *
     * @param userId 用户 ID
     * @param tokens 消耗的 token 数量
     * @throws CustomException 如果余额不足或用户不存在
     */
    @Transactional(rollbackFor = Exception.class)
    public void consumeLlmTokens(String userId, int tokens) {
        if (tokens <= 0) {
            throw new CustomException("消耗的 Token 数量必须大于 0", HttpStatus.BAD_REQUEST);
        }

        String key = buildLlmTokenKey(userId);
        Long currentBalance = getLlmTokenBalance(userId);

        if (currentBalance < tokens) {
            logger.warn("用户 {} 的 LLM token 实际用量超过剩余额度：remain={}, consumer={}", userId, currentBalance, tokens);
        }

        stringRedisTemplate.opsForValue().increment(key, -tokens);
        logger.info("用户 {} 消耗 LLM Token: {}, 剩余：{}", userId, tokens, currentBalance - tokens);

        // 记录 Token 消耗（按天聚合）
        recordTokenConsume(userId, UserTokenRecord.TokenType.LLM, tokens, currentBalance, currentBalance - tokens);
    }

    /**
     * 消耗用户的 Embedding Token
     *
     * @param userId 用户 ID
     * @param tokens 消耗的 token 数量
     * @throws CustomException 如果余额不足或用户不存在
     */
    @Transactional(rollbackFor = Exception.class)
    public void consumeEmbeddingTokens(String userId, int tokens) {
        if (tokens <= 0) {
            throw new CustomException("消耗的 Token 数量必须大于 0", HttpStatus.BAD_REQUEST);
        }

        String key = buildEmbeddingTokenKey(userId);
        Long currentBalance = getEmbeddingTokenBalance(userId);

        if (currentBalance < tokens) {
            logger.warn("用户 {} 的 Embedding token 实际用量超过剩余额度：remain={}, consumer={}", userId, currentBalance, tokens);
        }

        stringRedisTemplate.opsForValue().increment(key, -tokens);
        logger.info("用户 {} 消耗 Embedding Token: {}, 剩余：{}", userId, tokens, currentBalance - tokens);

        // 记录 Token 消耗（按天聚合）
        recordTokenConsume(userId, UserTokenRecord.TokenType.EMBEDDING, tokens, currentBalance, currentBalance - tokens);
    }


    // 用于总的请求次数记录
    private String buildQuotaKey(String scope, String userId) {
        return "quota:" + scope + ":requests:user:" + userId;
    }

    /**
     * 为用户增加总的请求次数
     */
    public void incrementUserTotalRequestCount(String scope, String userId) {
        String key = buildQuotaKey(scope, userId);
        stringRedisTemplate.opsForValue().increment(key, 1);
    }

    /**
     * 获取用户总的请求次数
     */
    public long getUserTotalRequestCount(String scope, String userId) {
        String key = buildQuotaKey(scope, userId);
        String val = stringRedisTemplate.opsForValue().get(key);
        return StringUtils.isBlank(val) ? 0 : Long.parseLong(val);
    }

    /**
     * 获取今日 Token 消耗排行榜
     *
     * @param tokenType Token 类型（LLM 或 EMBEDDING）
     * @param limit 返回数量限制
     * @return 今日消耗排行榜
     */
    public List<UserTokenRecord> getTodayTopConsumers(UserTokenRecord.TokenType tokenType, int limit) {
        LocalDate today = LocalDate.now();

        // 直接查询今日各用户的消耗统计并排序，数据库层面完成聚合和排序
        return userTokenRecordRepository.findTodayTopConsumersByTokenType(today, tokenType, Pageable.ofSize(limit));
    }

    /**
     * 为用户增加 LLM Token
     *
     * @param userId 用户 ID
     * @param tokens 增加的 token 数量
     */
    @Transactional(rollbackFor = Exception.class)
    public void addLlmTokens(String userId, long tokens) {
        addLlmTokens(userId, tokens, "购买套餐充值", null);
    }

    /**
     * 为用户增加 LLM Token
     *
     * @param userId 用户 ID
     * @param tokens 增加的 token 数量
     * @param reason 变动原因
     * @param remark 备注
     */
    @Transactional(rollbackFor = Exception.class)
    public void addLlmTokens(String userId, long tokens, String reason, String remark) {
        if (tokens <= 0) {
            throw new CustomException("增加的 Token 数量必须大于 0", HttpStatus.BAD_REQUEST);
        }
        String key = buildLlmTokenKey(userId);
        Long currentBalance = getLlmTokenBalance(userId);
        Long balanceAfter = safeAddTokenBalance(currentBalance, tokens);

        // 记录 Token 增加
        recordTokenIncrease(userId, UserTokenRecord.TokenType.LLM, tokens, currentBalance, balanceAfter, reason, remark);

        stringRedisTemplate.opsForValue().increment(key, tokens);
        logger.info("用户 {} 增加 LLM Token: {}, 当前余额：{}", userId, tokens, balanceAfter);
    }

    /**
     * 为用户增加 Embedding Token
     *
     * @param userId 用户 ID
     * @param tokens 增加的 token 数量
     */
    @Transactional(rollbackFor = Exception.class)
    public void addEmbeddingTokens(String userId, long tokens) {
        addEmbeddingTokens(userId, tokens, "购买套餐充值", null);
    }

    /**
     * 为用户增加 Embedding Token
     *
     * @param userId 用户 ID
     * @param tokens 增加的 token 数量
     * @param reason 变动原因
     * @param remark 备注
     */
    @Transactional(rollbackFor = Exception.class)
    public void addEmbeddingTokens(String userId, long tokens, String reason, String remark) {
        if (tokens <= 0) {
            throw new CustomException("增加的 Token 数量必须大于 0", HttpStatus.BAD_REQUEST);
        }

        String key = buildEmbeddingTokenKey(userId);
        Long currentBalance = getEmbeddingTokenBalance(userId);
        Long balanceAfter = safeAddTokenBalance(currentBalance, tokens);
        // 记录 Token 增加
        recordTokenIncrease(userId, UserTokenRecord.TokenType.EMBEDDING, tokens, currentBalance, balanceAfter, reason, remark);

        stringRedisTemplate.opsForValue().increment(key, tokens);
        logger.info("用户 {} 增加 Embedding Token: {}, 当前余额：{}", userId, tokens, balanceAfter);
    }

    private Long safeAddTokenBalance(Long currentBalance, long tokens) {
        try {
            return Math.addExact(currentBalance, tokens);
        } catch (ArithmeticException e) {
            throw new CustomException("Token 余额超过系统上限", HttpStatus.BAD_REQUEST);
        }
    }

    /**
     * 检查用户是否有足够的 LLM Token
     *
     * @param userId 用户 ID
     * @param tokens 需要的 token 数量
     * @return true-余额充足，false-余额不足
     */
    public boolean hasEnoughLlmTokens(String userId, int tokens) {
        Long balance = getLlmTokenBalance(userId);
        return balance >= tokens;
    }

    /**
     * 检查用户是否有足够的 Embedding Token
     *
     * @param userId 用户 ID
     * @param tokens 需要的 token 数量
     * @return true-余额充足，false-余额不足
     */
    public boolean hasEnoughEmbeddingTokens(String userId, int tokens) {
        Long balance = getEmbeddingTokenBalance(userId);
        return balance >= tokens;
    }

    /**
     * 构建 LLM Token Redis Key
     */
    private String buildLlmTokenKey(String userId) {
        return LLM_TOKEN_KEY_PREFIX + userId;
    }

    /**
     * 构建 Embedding Token Redis Key
     */
    private String buildEmbeddingTokenKey(String userId) {
        return EMBEDDING_TOKEN_KEY_PREFIX + userId;
    }

    private long resolveInitToken(String userId, UsageQuotaProperties.DailyTokenQuota quota) {
        long adminInitTokens = quota.getAdminInitTokens();
        if (adminInitTokens > 0 && isAdminUser(userId)) {
            return adminInitTokens;
        }
        return quota.getInitTokens();
    }

    private boolean isAdminUser(String userId) {
        if (StringUtils.isBlank(userId)) {
            return false;
        }
        try {
            return userRepository.findById(Long.parseLong(userId))
                    .map(User::getRole)
                    .filter(User.Role.ADMIN::equals)
                    .isPresent();
        } catch (NumberFormatException e) {
            logger.debug("用户 ID 不是数字，跳过管理员初始额度判断: {}", userId);
            return false;
        }
    }

    /**
     * 记录 Token 增加
     */
    private void recordTokenIncrease(String userId,
                                     UserTokenRecord.TokenType tokenType,
                                     Long amount,
                                     Long balanceBefore,
                                     Long balanceAfter,
                                     String reason,
                                     String remark) {
        try {
            recordTokenIncreaseOrThrow(userId, tokenType, amount, balanceBefore, balanceAfter, reason, remark);
        } catch (Exception e) {
            logger.error("记录 Token 增加失败：userId={}, type={}, amount={}", userId, tokenType, amount, e);
        }
    }

    // 赠送等需要账实一致的路径用这个变体：写账失败上抛由调用方补偿
    private void recordTokenIncreaseOrThrow(String userId,
                                            UserTokenRecord.TokenType tokenType,
                                            Long amount,
                                            Long balanceBefore,
                                            Long balanceAfter,
                                            String reason,
                                            String remark) {
        UserTokenRecord record = new UserTokenRecord();
        record.setUserId(userId);
        record.setRecordDate(LocalDate.now());
        record.setTokenType(tokenType);
        record.setChangeType(UserTokenRecord.ChangeType.INCREASE);
        record.setAmount(amount);
        record.setBalanceBefore(balanceBefore);
        record.setBalanceAfter(balanceAfter);
        record.setReason(reason == null ? "" : reason);
        record.setRemark(remark == null ? "" : remark);
        record.setRequestCount(0L);

        userTokenRecordRepository.save(record);
        logger.debug("记录 Token 增加：userId={}, type={}, amount={}", userId, tokenType, amount);
    }

    /**
     * 记录 Token 消耗（按天聚合）
     */
    private void recordTokenConsume(String userId,
                                    UserTokenRecord.TokenType tokenType,
                                    Integer amount,
                                    Long balanceBefore,
                                    Long balanceAfter) {
        try {
            LocalDate today = LocalDate.now();

            // 查找当天已存在的消耗记录
            userTokenRecordRepository.findByUserIdAndRecordDateAndTokenTypeAndChangeType(
                    userId, today, tokenType, UserTokenRecord.ChangeType.CONSUME
            ).ifPresentOrElse(
                    // 如果存在，则累加数量和请求次数
                    existingRecord -> {
                        existingRecord.setAmount(existingRecord.getAmount() + amount);
                        existingRecord.setBalanceAfter(balanceAfter);
                        existingRecord.setRequestCount(existingRecord.getRequestCount() + 1);
                        userTokenRecordRepository.save(existingRecord);
                        logger.debug("更新 Token 消耗记录：userId={}, type={}, totalAmount={}, totalRequestCount={}",
                                userId, tokenType, existingRecord.getAmount(), existingRecord.getRequestCount());
                    },
                    // 如果不存在，则创建新记录
                    () -> {
                        UserTokenRecord record = new UserTokenRecord();
                        record.setUserId(userId);
                        record.setRecordDate(today);
                        record.setTokenType(tokenType);
                        record.setChangeType(UserTokenRecord.ChangeType.CONSUME);
                        record.setAmount((long) amount);
                        record.setBalanceBefore(balanceBefore);
                        record.setBalanceAfter(balanceAfter);
                        record.setReason("对话使用");
                        record.setRequestCount(1L);
                        userTokenRecordRepository.save(record);
                        logger.debug("新建 Token 消耗记录：userId={}, type={}, amount={}", userId, tokenType, amount);
                    }
            );
        } catch (Exception e) {
            logger.error("记录 Token 消耗失败：userId={}, type={}, amount={}", userId, tokenType, amount, e);
        }
    }

    /**
     * 分页查询用户 Token 记录
     *
     * @param userId 用户 ID
     * @param page 页码（从 0 开始）
     * @param size 每页大小
     * @return 分页结果
     */
    public Page<UserTokenRecord> getUserTokenRecords(String userId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "recordDate"));
        Page<UserTokenRecord> recordPage = userTokenRecordRepository.findByUserIdOrderByRecordDateDesc(userId, pageable);
        return recordPage;
    }

    public Long getUserLlmTotalIncreaseTokens(String userId) {
        return getUserTotalIncreaseTokens(userId, UserTokenRecord.TokenType.LLM);
    }

    public Long getUserEmbeddingTotalIncreaseTokens(String userId) {
        return getUserTotalIncreaseTokens(userId, UserTokenRecord.TokenType.EMBEDDING);
    }

    /**
     * 获取用户总 Token 增加量
     *
     * @param userId 用户 ID
     * @param tokenType Token 类型
     * @return 总 Token 增加量
     */
    public Long getUserTotalIncreaseTokens(String userId, UserTokenRecord.TokenType tokenType) {
        return userTokenRecordRepository.sumAmountByUserIdAndTokenTypeAndChangeType(
                userId, tokenType, UserTokenRecord.ChangeType.INCREASE
        );
    }


    // 用户的每天对话次数
    public long getUserDailyChatCount(String userId, LocalDate day) {
        Optional<UserDailyChatCount> record = userDailyChatCountRepository.findByUserIdAndRecordDate(userId, day);
        return record.map(UserDailyChatCount::getChatRequestCount).orElse(0L);
    }

    /**
     * 批量获取多个用户指定日期的聊天次数，缺失的用户不出现在结果中（视为 0）。
     */
    public Map<String, Long> getUserDailyChatCounts(List<String> userIds, LocalDate day) {
        Map<String, Long> result = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return result;
        }
        for (List<String> batch : partition(userIds)) {
            for (UserDailyChatCount record : userDailyChatCountRepository.findByUserIdInAndRecordDate(batch, day)) {
                result.put(record.getUserId(), record.getChatRequestCount());
            }
        }
        return result;
    }

    /**
     * 批量获取多个用户各 Token 类型的充值总量统计（分组查询，避免逐用户 SUM）。
     */
    public List<UserTokenIncreaseStat> getUserIncreaseStats(List<String> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return List.of();
        }
        List<UserTokenIncreaseStat> result = new ArrayList<>();
        for (List<String> batch : partition(userIds)) {
            result.addAll(userTokenRecordRepository.sumIncreaseTokensByUserIds(batch));
        }
        return result;
    }

    /**
     * 批量读取用户余额与请求次数计数器：每用户 4 个 key 合并为一次 MGET（按批分片）。
     * 远端 Redis 走隧道时单次往返数百毫秒，批量读取把 N 个用户的几十次串行往返压缩为每批一次。
     * 余额 key 缺失且对应额度启用时，回退到单用户初始化路径（首次访问赠送初始额度并落库）；
     * 额度停用时不触发初始化，与旧版逐用户视图的语义一致。
     */
    public UserUsageCounters getUserUsageCounters(List<String> userIds) {
        Map<String, Long> llmBalances = new HashMap<>();
        Map<String, Long> embeddingBalances = new HashMap<>();
        Map<String, Long> llmRequestCounts = new HashMap<>();
        Map<String, Long> embeddingRequestCounts = new HashMap<>();
        if (userIds == null || userIds.isEmpty()) {
            return new UserUsageCounters(llmBalances, embeddingBalances, llmRequestCounts, embeddingRequestCounts);
        }

        boolean llmEnabled = usageQuotaProperties.getLlm().isEnabled();
        boolean embeddingEnabled = usageQuotaProperties.getEmbedding().isEnabled();

        for (List<String> batch : partition(userIds)) {
            List<String> keys = new ArrayList<>(batch.size() * KEYS_PER_USER);
            for (String userId : batch) {
                keys.add(buildLlmTokenKey(userId));
                keys.add(buildEmbeddingTokenKey(userId));
                keys.add(buildQuotaKey("llm", userId));
                keys.add(buildQuotaKey("embedding", userId));
            }
            List<String> values = stringRedisTemplate.opsForValue().multiGet(keys);

            for (int i = 0; i < batch.size(); i++) {
                String userId = batch.get(i);
                int offset = i * KEYS_PER_USER;
                String rawLlmBalance = getValueAt(values, offset);
                String rawEmbeddingBalance = getValueAt(values, offset + 1);
                long llmBalance = resolveLlmBalanceFromBatch(userId, rawLlmBalance, llmEnabled);
                long embeddingBalance = resolveEmbeddingBalanceFromBatch(userId, rawEmbeddingBalance, embeddingEnabled);
                llmBalances.put(userId, llmBalance);
                embeddingBalances.put(userId, embeddingBalance);
                String rawLlmRequestCount = getValueAt(values, offset + 2);
                String rawEmbeddingRequestCount = getValueAt(values, offset + 3);
                llmRequestCounts.put(userId, parseCounter(rawLlmRequestCount));
                embeddingRequestCounts.put(userId, parseCounter(rawEmbeddingRequestCount));
            }
        }
        return new UserUsageCounters(llmBalances, embeddingBalances, llmRequestCounts, embeddingRequestCounts);
    }

    private String getValueAt(List<String> values, int index) {
        return values == null ? null : values.get(index);
    }

    private long resolveLlmBalanceFromBatch(String userId, String rawValue, boolean enabled) {
        if (!StringUtils.isBlank(rawValue)) {
            return parseCounter(rawValue);
        }
        if (!enabled) {
            return 0L;
        }
        return getLlmTokenBalance(userId);
    }

    private long resolveEmbeddingBalanceFromBatch(String userId, String rawValue, boolean enabled) {
        if (!StringUtils.isBlank(rawValue)) {
            return parseCounter(rawValue);
        }
        if (!enabled) {
            return 0L;
        }
        return getEmbeddingTokenBalance(userId);
    }

    // 批量查询分片上限：防止 MGET 阻塞 Redis 单线程、IN 列表过长拖慢 MySQL
    private static final int BATCH_SIZE = 500;

    private static List<List<String>> partition(List<String> userIds) {
        List<List<String>> batches = new ArrayList<>();
        for (int from = 0; from < userIds.size(); from += BATCH_SIZE) {
            batches.add(userIds.subList(from, Math.min(from + BATCH_SIZE, userIds.size())));
        }
        return batches;
    }

    private long parseCounter(String value) {
        if (StringUtils.isBlank(value)) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            logger.warn("无法解析 usage counter：value={}", value);
            return 0L;
        }
    }

    /**
     * 用户用量计数器批量读取结果：LLM/Embedding 余额与累计请求次数，按 userId 索引。
     */
    public record UserUsageCounters(
            Map<String, Long> llmBalances,
            Map<String, Long> embeddingBalances,
            Map<String, Long> llmRequestCounts,
            Map<String, Long> embeddingRequestCounts
    ) {
    }

    public void updateUserDailyChatCount(String userId, LocalDate day) {
        // 尝试更新或插入当日记录
        userDailyChatCountRepository.findByUserIdAndRecordDate(userId, day)
                .ifPresentOrElse(
                        record -> {
                            record.setChatRequestCount(record.getChatRequestCount() + 1);
                            userDailyChatCountRepository.save(record);
                        },
                        () -> {
                            UserDailyChatCount newRecord = new UserDailyChatCount();
                            newRecord.setUserId(userId);
                            newRecord.setRecordDate(day);
                            newRecord.setChatRequestCount(1L);
                            userDailyChatCountRepository.save(newRecord);
                        }
                );
    }


    /**
     * 根据类型查询每日统计数据
     */
    public List<DailyUsageStat> getDailyStatsByType(
            LocalDate startDate,
            LocalDate endDate,
            UserTokenRecord.TokenType tokenType
    ) {
        return userTokenRecordRepository.findDailyUsageStatsByDateRangeAndTokenType(
                startDate, endDate, tokenType
        );
    }

    public List<DailyReqCountStat> getDailyReqCountStats(
            LocalDate startDate,
            LocalDate endDate
    ) {
        return userDailyChatCountRepository.findDailyChatCountStatsByDateRange(startDate, endDate);
    }

    /**
     * 获取 Token 余额不足的用户列表（用于预警）- 使用 JPQL 子查询
     *
     * @param tokenType Token 类型
     * @param minBalance 最低余额阈值
     * @return 需要预警的用户列表
     */
    public List<UserTokenRecord> getLowBalanceUsers(UserTokenRecord.TokenType tokenType,
                                                    long minBalance) {
        // 直接使用 Repository 的 JPQL 子查询方法
        return userTokenRecordRepository.findUsersWithLowBalance(tokenType, minBalance);
    }
}

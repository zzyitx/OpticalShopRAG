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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户 Token 管理服务
 * 负责管理用户的全局可用 Token（LLM Token 和 Embedding Token）
 *
 * @author YiHui
 * @date 2026/3/18
 */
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

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long getLlmTokenBalance(String userId) {
        return readBalance(userId, UserTokenRecord.TokenType.LLM);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Long getEmbeddingTokenBalance(String userId) {
        return readBalance(userId, UserTokenRecord.TokenType.EMBEDDING);
    }

    private long readBalance(String userId, UserTokenRecord.TokenType type) {
        // 常规校验无需锁定历史流水，无账本才进初始化路径，拿到用户锁后必须再次确认。
        Long balance = userTokenRecordRepository.balance(userId, type);
        if (balance != null) {
            return balance;
        }
        String legacy = legacyBalance(userId, type);
        return currentBalance(userId, type, lockAccount(userId), legacy, false);
    }

    private String legacyBalance(String userId, UserTokenRecord.TokenType type) {
        String key = type == UserTokenRecord.TokenType.LLM ? buildLlmTokenKey(userId) : buildEmbeddingTokenKey(userId);
        return stringRedisTemplate.opsForValue().get(key);
    }

    private User lockAccount(String userId) {
        try {
            return userRepository.findForUpdateById(Long.parseLong(userId)).orElse(null);
        } catch (NumberFormatException ignored) {
            // 文本型计费标识不对应 users 行，只能锁定已有流水。
            return null;
        }
    }

    private long currentBalance(String userId, UserTokenRecord.TokenType type, User account,
                                String legacy, boolean writing) {
        // 用户行串行化所有余额写入。READ_COMMITTED 在等锁后获取新快照，避免对没有流水的范围加间隙锁。
        Long balance = userTokenRecordRepository.balance(userId, type);
        if (balance != null) {
            return balance;
        }
        if (legacy != null) {
            // 老版本存在只改 Redis 未写账的账号。零和欠额也代表已有余额，不能再次发放注册赠送。
            long previous = Long.parseLong(legacy);
            if (writing && previous != 0) {
                recordCreditOrOpeningBalance(userId, type, previous, 0L, previous, "历史余额承接", null);
            }
            return previous;
        }
        var quota = type == UserTokenRecord.TokenType.LLM
                ? usageQuotaProperties.getLlm() : usageQuotaProperties.getEmbedding();
        long initial = initialBalance(quota, account != null && account.getRole() == User.Role.ADMIN);
        recordCreditOrOpeningBalance(userId, type, initial, 0L, initial, "注册赠送", null);
        return initial;
    }

    private long initialBalance(UsageQuotaProperties.DailyTokenQuota quota, boolean admin) {
        return admin && quota.getAdminInitTokens() > 0 ? quota.getAdminInitTokens() : quota.getInitTokens();
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void consumeLlmTokens(String userId, int tokens) {
        consumeTokens(userId, UserTokenRecord.TokenType.LLM, tokens);
    }

    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void consumeEmbeddingTokens(String userId, int tokens) {
        consumeTokens(userId, UserTokenRecord.TokenType.EMBEDDING, tokens);
    }

    private void consumeTokens(String userId, UserTokenRecord.TokenType type, int tokens) {
        if (tokens <= 0) {
            throw new CustomException("消耗的 Token 数量必须大于 0", HttpStatus.BAD_REQUEST);
        }
        boolean llm = type == UserTokenRecord.TokenType.LLM;
        String legacy = legacyBalance(userId, type);
        long before = currentBalance(userId, type, lockAccount(userId), legacy, true);
        if (before < tokens) {
            logger.warn("用户 {} 的 {} 实际用量超过剩余额度，剩余 {}，消耗 {}", userId, type, before, tokens);
        }
        recordTokenConsume(userId, type, tokens, before, Math.subtractExact(before, tokens));
        incrementCounterAfterCommit(buildQuotaKey(llm ? "llm" : "embedding", userId));
    }

    private void incrementCounterAfterCommit(String requestKey) {
        // 只维护旧请求计数。余额不再写入 Redis，消除迟到回填和事务回滚留下的错误增量。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    stringRedisTemplate.opsForValue().increment(requestKey, 1);
                } catch (RuntimeException e) {
                    logger.error("Token 流水已提交，旧请求计数更新失败，key={}", requestKey, e);
                }
            }
        });
    }

    // 用于总的请求次数记录
    private String buildQuotaKey(String scope, String userId) {
        return "quota:" + scope + ":requests:user:" + userId;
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

    /** 管理员追加和订单结算均允许单类权益，两类同时追加时只能整笔提交。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public void addTokens(String userId, long llmTokens, long embeddingTokens, String reason, String remark) {
        if (llmTokens < 0 || embeddingTokens < 0 || (llmTokens == 0 && embeddingTokens == 0)) {
            throw new CustomException("追加 Token 数量无效", HttpStatus.BAD_REQUEST);
        }
        // 先取得可能需要承接的旧值，再按用户、LLM、Embedding 的固定顺序加锁，锁内只访问账本。
        String llmLegacy = llmTokens > 0 ? legacyBalance(userId, UserTokenRecord.TokenType.LLM) : null;
        String embeddingLegacy = embeddingTokens > 0 ? legacyBalance(userId, UserTokenRecord.TokenType.EMBEDDING) : null;
        User account = lockAccount(userId);
        if (llmTokens > 0) {
            credit(userId, account, UserTokenRecord.TokenType.LLM, llmLegacy, llmTokens, reason, remark);
        }
        if (embeddingTokens > 0) {
            credit(userId, account, UserTokenRecord.TokenType.EMBEDDING, embeddingLegacy, embeddingTokens, reason, remark);
        }
    }

    private void credit(String userId, User account, UserTokenRecord.TokenType type, String legacy,
                        long tokens, String reason, String remark) {
        long before = currentBalance(userId, type, account, legacy, true);
        long after = safeAddTokenBalance(before, tokens);
        recordCreditOrOpeningBalance(userId, type, tokens, before, after, reason, remark);
    }

    private Long safeAddTokenBalance(Long currentBalance, long tokens) {
        try {
            return Math.addExact(currentBalance, tokens);
        } catch (ArithmeticException e) {
            throw new CustomException("Token 余额超过系统上限", HttpStatus.BAD_REQUEST);
        }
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

    // 任何写账异常都必须上抛，防止订单已成功但用户流水缺失。
    private void recordCreditOrOpeningBalance(String userId,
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
        // 旧余额为负时用借方期初记录承接，数量按表约定始终为非负数，不增加请求次数。
        record.setChangeType(amount < 0 ? UserTokenRecord.ChangeType.CONSUME : UserTokenRecord.ChangeType.INCREASE);
        record.setAmount(Math.absExact(amount));
        record.setBalanceBefore(balanceBefore);
        record.setBalanceAfter(balanceAfter);
        record.setReason(reason == null ? "" : reason);
        record.setRemark(remark == null ? "" : remark);
        record.setRequestCount(0L);

        userTokenRecordRepository.save(record);
        logger.debug("记录 Token 调整：userId={}, type={}, amount={}", userId, tokenType, amount);
    }

    /**
     * 记录 Token 消耗（按天聚合）
     */
    private void recordTokenConsume(String userId,
                                    UserTokenRecord.TokenType tokenType,
                                    Integer amount,
                                    Long balanceBefore,
                                    Long balanceAfter) {
        LocalDate today = LocalDate.now();
        UserTokenRecord record = userTokenRecordRepository.findByUserIdAndRecordDateAndTokenTypeAndChangeType(
                userId, today, tokenType, UserTokenRecord.ChangeType.CONSUME
        ).orElseGet(() -> {
            UserTokenRecord initial = new UserTokenRecord();
            initial.setUserId(userId);
            initial.setRecordDate(today);
            initial.setTokenType(tokenType);
            initial.setChangeType(UserTokenRecord.ChangeType.CONSUME);
            initial.setAmount(0L);
            initial.setBalanceBefore(balanceBefore);
            initial.setReason("对话使用");
            return initial;
        });
        // 当日首笔保留初始快照，后续只累计用量、次数并刷新末次余额。
        record.setAmount(Math.addExact(record.getAmount(), amount.longValue()));
        record.setRequestCount(Math.incrementExact(record.getRequestCount()));
        record.setBalanceAfter(balanceAfter);
        userTokenRecordRepository.save(record);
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
     * 只读看板用此结果兼容旧账号。缺键时仅展示首次可用额度，不写赠送、不回填。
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
            boolean hasAdminGrant = usageQuotaProperties.getLlm().getAdminInitTokens() > 0
                    || usageQuotaProperties.getEmbedding().getAdminInitTokens() > 0;
            List<Long> ids = hasAdminGrant ? batch.stream().filter(id -> id.matches("[0-9]{1,18}"))
                    .map(Long::valueOf).toList() : List.of();
            var admins = ids.isEmpty() ? java.util.Set.<String>of() : userRepository.findIdsByIdInAndRole(ids, User.Role.ADMIN)
                    .stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());

            for (int i = 0; i < batch.size(); i++) {
                String userId = batch.get(i);
                int offset = i * KEYS_PER_USER;
                String rawLlmBalance = getValueAt(values, offset);
                String rawEmbeddingBalance = getValueAt(values, offset + 1);
                boolean admin = admins.contains(userId);
                long llmBalance = llmEnabled && rawLlmBalance == null
                        ? initialBalance(usageQuotaProperties.getLlm(), admin) : parseCounter(rawLlmBalance);
                long embeddingBalance = embeddingEnabled && rawEmbeddingBalance == null
                        ? initialBalance(usageQuotaProperties.getEmbedding(), admin) : parseCounter(rawEmbeddingBalance);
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
        return userTokenRecordRepository.findUsersWithLowBalance(tokenType, minBalance);
    }
}

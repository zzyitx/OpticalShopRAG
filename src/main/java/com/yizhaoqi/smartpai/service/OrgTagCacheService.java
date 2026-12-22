package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 组织标签权限服务：直接基于已加载的数据库成员关系计算有效组织标签，
 * 并兼容清理旧版本遗留在 Redis 中的组织标签缓存快照。
 */
@Service
public class OrgTagCacheService {

    private static final Logger logger = LoggerFactory.getLogger(OrgTagCacheService.class);
    private static final String USER_ORG_TAGS_KEY_PREFIX = "user:org_tags:";
    private static final String USER_PRIMARY_ORG_KEY_PREFIX = "user:primary_org:";
    private static final String USER_EFFECTIVE_TAGS_KEY_PREFIX = "user:effective_org_tags:";
    private static final String DEFAULT_ORG_TAG = "DEFAULT";
    private static final String PRIVATE_TAG_PREFIX = "PRIVATE_";

    @Autowired
    private RedisTemplate<String, Object> redisTemplate;

    @Autowired
    private OrganizationTagRepository organizationTagRepository;

    /**
     * 解析用户身上直接绑定的组织标签，自动去空格、去空串并保持去重后的顺序。
     */
    static List<String> directTags(User user) {
        if (user == null || user.getOrgTags() == null || user.getOrgTags().isBlank()) {
            return Collections.emptyList();
        }

        String[] rawTags = user.getOrgTags().split(",");
        Set<String> uniqueTags = new LinkedHashSet<>();
        for (String rawTag : rawTags) {
            String trimmedTag = rawTag.trim();
            if (!trimmedTag.isEmpty()) {
                uniqueTags.add(trimmedTag);
            }
        }
        return new ArrayList<>(uniqueTags);
    }

    /**
     * 计算用户的有效组织标签集合：包含直接所属的组织标签、向上继承的父组织标签以及默认组织。
     */
    public List<String> getUserEffectiveOrgTags(User user) {
        Set<String> effectiveTags = new LinkedHashSet<>();
        List<String> directTagList = directTags(user);
        for (String directTag : directTagList) {
            collectTagAndParents(directTag, effectiveTags);
        }
        effectiveTags.add(DEFAULT_ORG_TAG);
        return Collections.unmodifiableList(new ArrayList<>(effectiveTags));
    }

    /**
     * 沿父标签链向上收集组织权限。私人空间按文件所有者授权，不参与组织继承；
     * 若历史数据出现循环引用，遇到已收集的标签即停止。
     */
    private void collectTagAndParents(String startTagId, Set<String> effectiveTags) {
        String currentTagId = startTagId;
        while (currentTagId != null && !currentTagId.isBlank()) {
            if (currentTagId.startsWith(PRIVATE_TAG_PREFIX)) {
                break;
            }
            if (effectiveTags.contains(currentTagId)) {
                break;
            }
            effectiveTags.add(currentTagId);

            Optional<OrganizationTag> tagOptional = organizationTagRepository.findByTagId(currentTagId);
            if (tagOptional.isEmpty()) {
                break;
            }
            currentTagId = tagOptional.get().getParentTag();
        }
    }

    /**
     * 在事务提交后清理指定用户的旧版组织标签缓存键；若当前不在事务中则立即清理。
     */
    public void invalidateUserAfterCommit(String username) {
        List<String> legacyKeys = List.of(
                USER_ORG_TAGS_KEY_PREFIX + username,
                USER_PRIMARY_ORG_KEY_PREFIX + username,
                USER_EFFECTIVE_TAGS_KEY_PREFIX + username
        );
        executeAfterCommit(new Runnable() {
            @Override
            public void run() {
                redisTemplate.delete(legacyKeys);
            }
        });
    }

    /**
     * 在事务提交后清理所有用户的有效组织标签旧缓存键。
     */
    public void invalidateAllEffectiveTagsCache() {
        executeAfterCommit(new Runnable() {
            @Override
            public void run() {
                Set<String> keys = redisTemplate.keys(USER_EFFECTIVE_TAGS_KEY_PREFIX + "*");
                if (keys != null && !keys.isEmpty()) {
                    redisTemplate.delete(keys);
                }
            }
        });
    }

    /**
     * 注册事务提交后回调：事务回滚时不得提前删缓存，Redis 清理失败也不影响已提交的数据库事务。
     */
    private void executeAfterCommit(Runnable cleanupTask) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new AfterCommitCacheCleaner(cleanupTask)
            );
        } else {
            runCleanupSafely(cleanupTask);
        }
    }

    private void runCleanupSafely(Runnable cleanupTask) {
        try {
            cleanupTask.run();
        } catch (RuntimeException e) {
            logger.warn("组织权限旧缓存清理失败", e);
        }
    }

    private class AfterCommitCacheCleaner implements TransactionSynchronization {

        private final Runnable cleanupTask;

        private AfterCommitCacheCleaner(Runnable cleanupTask) {
            this.cleanupTask = cleanupTask;
        }

        @Override
        public void afterCommit() {
            runCleanupSafely(cleanupTask);
        }
    }
}

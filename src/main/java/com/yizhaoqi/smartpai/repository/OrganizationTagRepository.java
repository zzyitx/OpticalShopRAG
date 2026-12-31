package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.OrganizationTag;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrganizationTagRepository extends JpaRepository<OrganizationTag, String> {
    // 用户组织详情仅读取展示字段和上传上限，避免连带加载创建人。
    List<TagDetails> findDetailsByTagIdIn(Collection<String> tagIds);
    Optional<TagDetails> findDetailsByTagId(String tagId);

    record TagDetails(String tagId, String name, String description, Long uploadMaxSizeBytes) {
    }

    Optional<OrganizationTag> findByTagId(String tagId);
    List<OrganizationTag> findByTagIdIn(Collection<String> tagIds);
    List<OrganizationTag> findByParentTag(String parentTag);
    boolean existsByTagId(String tagId);
} 
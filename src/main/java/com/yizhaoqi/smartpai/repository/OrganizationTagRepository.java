package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.OrganizationTag;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface OrganizationTagRepository extends JpaRepository<OrganizationTag, String> {
    Optional<OrganizationTag> findByTagId(String tagId);
    List<OrganizationTag> findByTagIdIn(Collection<String> tagIds);
    List<OrganizationTag> findByParentTag(String parentTag);

    // 权限继承只需要父标签，避免加载组织实体及其创建人。
    @Query("select t.parentTag from OrganizationTag t where t.tagId = :tagId")
    Optional<String> findParentTagByTagId(String tagId);

    boolean existsByTagId(String tagId);
} 
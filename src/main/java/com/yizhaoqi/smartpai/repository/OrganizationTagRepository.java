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

    // 文件列表只需标签标识和显示名，避免加载组织实体及其创建人。
    @Query("select t.tagId as tagId, t.name as name from OrganizationTag t where t.tagId in :tagIds")
    List<TagName> findNamesByTagIdIn(Collection<String> tagIds);

    interface TagName {
        String getTagId();
        String getName();
    }

    List<OrganizationTag> findByParentTag(String parentTag);
    boolean existsByTagId(String tagId);
}

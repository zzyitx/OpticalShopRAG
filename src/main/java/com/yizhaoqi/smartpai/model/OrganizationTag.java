package com.yizhaoqi.smartpai.model;

import com.fasterxml.jackson.annotation.JsonIncludeProperties;
import jakarta.persistence.*;
import lombok.Data;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "organization_tags")
public class OrganizationTag {
    /** 组织标签的唯一标识，供成员关系和上传文件引用。 */
    @Id
    @Column(name = "tag_id")
    private String tagId;

    /** 管理页和组织选择器使用的显示名称。 */
    @Column(nullable = false)
    private String name;

    /** 组织职责或使用范围的补充说明。 */
    @Column(columnDefinition = "TEXT")
    private String description;

    /** 上级组织的标签标识，根节点没有上级。 */
    @Column(name = "parent_tag", length = 255)
    private String parentTag;

    /** 普通成员单文件上传上限，单位为字节。空值表示未额外限制。 */
    @Column(name = "upload_max_size_bytes")
    private Long uploadMaxSizeBytes;

    /** 创建组织的用户，接口仅展示账号标识和名称。 */
    @JsonIncludeProperties({"id", "username"})
    @ManyToOne
    @JoinColumn(name = "created_by", nullable = false)
    private User createdBy;

    /** 组织首次保存的本地时间，由持久化层生成。 */
    @CreationTimestamp
    private LocalDateTime createdAt;

    /** 最近一次修改组织信息的本地时间。 */
    @UpdateTimestamp
    private LocalDateTime updatedAt;
} 

package com.yizhaoqi.smartpai.model;

import com.fasterxml.jackson.annotation.JsonIncludeProperties;
import jakarta.persistence.*;
import lombok.Data;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "invite_codes", indexes = {
        @Index(name = "idx_invite_code_code", columnList = "code", unique = true),
        @Index(name = "idx_invite_code_enabled", columnList = "enabled")
})
public class InviteCode {

    /** 邀请码记录主键，管理端编辑和停用时使用。 */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 发放给注册用户的唯一邀请码，按规范化后的值校验。 */
    @Column(nullable = false, unique = true, length = 64)
    private String code;

    /** 允许成功注册的总次数，至少为一次。 */
    @Column(name = "max_uses", nullable = false)
    private Integer maxUses;

    /** 已成功兑换的次数，在注册事务内持锁累加。 */
    @Column(name = "used_count", nullable = false)
    private Integer usedCount = 0;

    /** 邀请码的本地失效时间，留空表示长期有效。 */
    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    /** 是否开放兑换。停用后不再接受新的注册。 */
    @Column(nullable = false)
    private Boolean enabled = true;

    /** 发放邀请码的管理员，接口只返回展示和定位创建者需要的字段。 */
    @JsonIncludeProperties({"id", "username"})
    @ManyToOne
    @JoinColumn(name = "created_by", nullable = false)
    private User createdBy;

    /** 创建时间，由持久化层首次写入时生成。 */
    @CreationTimestamp
    private LocalDateTime createdAt;

    /** 最后修改时间，兑换和管理操作均会更新。 */
    @UpdateTimestamp
    private LocalDateTime updatedAt;
}

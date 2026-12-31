package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.InviteCode;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.Optional;

public interface InviteCodeRepository extends JpaRepository<InviteCode, Long> {

    Optional<InviteCode> findByCode(String code);

    boolean existsByCodeIn(Collection<String> codes);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from InviteCode i where i.code = :code")
    Optional<InviteCode> findByCodeForUpdate(@Param("code") String code);

    // 编辑与兑换必须竞争同一条记录，避免管理端用旧的已用次数覆盖刚完成的注册。
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from InviteCode i where i.id = :id")
    Optional<InviteCode> findByIdForUpdate(@Param("id") Long id);

    Page<InviteCode> findByEnabled(Boolean enabled, Pageable pageable);
}

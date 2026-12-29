package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.RechargeOrder;
import com.yizhaoqi.smartpai.model.RechargeOrder.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 充值订单数据访问层
 * @author YiHui
 * @date 2026/3/18
 */
@Repository
public interface RechargeOrderRepository extends JpaRepository<RechargeOrder, Long> {
    
    // 查单前仅投影状态，避免一级缓存中的旧实体覆盖稍后加锁读取的支付结果。
    @Query("select o.status from RechargeOrder o where o.tradeNo = :tradeNo and o.userId = :userId")
    Optional<OrderStatus> findOwnedStatus(String tradeNo, String userId);

    Optional<RechargeOrder> findByTradeNoAndUserId(String tradeNo, String userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RechargeOrder> findForUpdateByTradeNo(String tradeNo);
    
    List<RechargeOrder> findByUserIdOrderByCreatedAtDesc(String userId);
    
    List<RechargeOrder> findByUserIdAndStatusOrderByCreatedAtDesc(String userId, OrderStatus status);
}

package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreInboundOrder;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface StoreInboundOrderRepository extends JpaRepository<StoreInboundOrder, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select orders from StoreInboundOrder orders where orders.id = :id")
    Optional<StoreInboundOrder> findByIdForUpdate(@Param("id") Long id);

    /** 列表只读单据摘要，避免加载入库单实体时逐单读取明细。 */
    @Query("""
            select orders.id as id, orders.orderNo as orderNo, orders.status as status
            from StoreInboundOrder orders
            where (:orderNo is null or lower(orders.orderNo) = lower(:orderNo))
              and (:status is null or orders.status = :status)
              and (:startAt is null or orders.createdAt >= :startAt)
              and (:endAt is null or orders.createdAt < :endAt)
            order by orders.createdAt desc, orders.id desc
            """)
    List<OrderSummary> searchOrders(@Param("orderNo") String orderNo,
                                    @Param("status") StoreInboundOrder.InboundStatus status,
                                    @Param("startAt") LocalDateTime startAt,
                                    @Param("endAt") LocalDateTime endAt,
                                    Pageable pageable);

    interface OrderSummary {
        Long getId();
        String getOrderNo();
        StoreInboundOrder.InboundStatus getStatus();
    }
}

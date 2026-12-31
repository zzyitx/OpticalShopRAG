package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreOutboundOrder;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface StoreOutboundOrderRepository extends JpaRepository<StoreOutboundOrder, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select orders from StoreOutboundOrder orders where orders.id = :id")
    Optional<StoreOutboundOrder> findByIdForUpdate(@Param("id") Long id);

    /** 列表只读单据摘要，避免加载出库单实体时逐单读取明细。 */
    @Query("""
            select orders.id as id, orders.orderNo as orderNo, orders.status as status
            from StoreOutboundOrder orders
            where (:orderNo is null or lower(orders.orderNo) = lower(:orderNo))
              and (:status is null or orders.status = :status)
              and (:startAt is null or orders.createdAt >= :startAt)
              and (:endAt is null or orders.createdAt < :endAt)
            order by orders.createdAt desc, orders.id desc
            """)
    List<OrderSummary> searchOrders(@Param("orderNo") String orderNo,
                                    @Param("status") StoreOutboundOrder.OutboundStatus status,
                                    @Param("startAt") LocalDateTime startAt,
                                    @Param("endAt") LocalDateTime endAt,
                                    Pageable pageable);

    interface OrderSummary {
        Long getId();
        String getOrderNo();
        StoreOutboundOrder.OutboundStatus getStatus();
    }
}

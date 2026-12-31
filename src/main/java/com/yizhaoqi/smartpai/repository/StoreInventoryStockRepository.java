package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreInventoryStock;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface StoreInventoryStockRepository extends JpaRepository<StoreInventoryStock, Long>, StoreIdentifierLookup {

    Optional<StoreInventoryStock> findByProductSkuAndWarehouseCode(String productSku, String warehouseCode);

    /**
     * 原子补齐零库存行；重复键只对 id 做无变化更新，直接取得排他锁，避免共享锁升级死锁。
     * 不赋值业务字段或审计时间，已有库存快照保持不变。
     */
    @Modifying
    @Query(value = """
            INSERT INTO store_inventory_stock (
                product_sku, warehouse_code, current_quantity, available_quantity, safe_stock, status
            ) VALUES (
                :productSku, :warehouseCode, 0, 0, 0, 'OUT_OF_STOCK'
            )
            ON DUPLICATE KEY UPDATE id = id
            """, nativeQuery = true)
    int ensureStockRowExists(@Param("productSku") String productSku,
                             @Param("warehouseCode") String warehouseCode);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select stock from StoreInventoryStock stock
            where stock.productSku = :productSku and stock.warehouseCode = :warehouseCode
            """)
    Optional<StoreInventoryStock> findByProductSkuAndWarehouseCodeForUpdate(
            @Param("productSku") String productSku,
            @Param("warehouseCode") String warehouseCode
    );

    /** 只按库存快照的风险状态计数，正常和停用行均不计入预警。 */
    @Query("""
            select count(case when s.status = LOW_STOCK then 1 end) as lowStockCount,
                   count(case when s.status = OUT_OF_STOCK then 1 end) as outOfStockCount
            from StoreInventoryStock s
            where s.status in (LOW_STOCK, OUT_OF_STOCK)
            """)
    RiskCounts countRisks();

    interface RiskCounts {
        long getLowStockCount();
        long getOutOfStockCount();
    }

    @Query("""
            select stock from StoreInventoryStock stock
            where (:productSku is null or (
                (:useSkuIndex = false or stock.productSku = lower(:productSku))
                and lower(stock.productSku) = lower(:productSku)
            ))
              and (:status is null or stock.status = :status)
              and (
                :warningOnly = false
                or stock.status in (
                    com.yizhaoqi.smartpai.model.StoreInventoryStock.StockStatus.LOW_STOCK,
                    com.yizhaoqi.smartpai.model.StoreInventoryStock.StockStatus.OUT_OF_STOCK
                )
              )
            order by stock.status asc, stock.currentQuantity asc, stock.updatedAt desc
            """)
    List<StoreInventoryStock> searchStocks(@Param("productSku") String productSku,
                                           @Param("useSkuIndex") boolean useSkuIndex,
                                           @Param("status") StoreInventoryStock.StockStatus status,
                                           @Param("warningOnly") boolean warningOnly,
                                           Pageable pageable);

    default List<StoreInventoryStock> searchStocks(String productSku, StoreInventoryStock.StockStatus status,
                                                  boolean warningOnly, Pageable pageable) {
        return searchStocks(productSku, supportsIndexedEquality("store_inventory_stock.product_sku"),
                status, warningOnly, pageable);
    }
}

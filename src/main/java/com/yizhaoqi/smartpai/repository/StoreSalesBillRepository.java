package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreSalesBill;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public interface StoreSalesBillRepository extends JpaRepository<StoreSalesBill, Long> {

    @Query("select bill.id from StoreSalesBill bill")
    Page<Long> findBillIds(Pageable pageable);

    @EntityGraph(attributePaths = "items")
    List<StoreSalesBill> findByIdIn(List<Long> ids, Sort sort);

    @Override
    @EntityGraph(attributePaths = "items")
    List<StoreSalesBill> findAll(Sort sort);

    @EntityGraph(attributePaths = "items")
    List<StoreSalesBill> findByCustomerPhoneOrderByPurchaseDateDescCreatedAtDesc(String customerPhone);

    @Query("""
            select bill from StoreSalesBill bill
            where (:customerPhone is null or bill.customerPhone = :customerPhone)
              and (:customerName is null or lower(bill.customerName) like lower(concat('%', :customerName, '%')))
              and (:billNo is null or lower(bill.billNo) = lower(:billNo))
              and (:startDate is null or bill.purchaseDate >= :startDate)
              and (:endDate is null or bill.purchaseDate <= :endDate)
            order by bill.purchaseDate desc, bill.createdAt desc
            """)
    List<StoreSalesBill> searchBills(@Param("customerPhone") String customerPhone,
                                     @Param("customerName") String customerName,
                                     @Param("billNo") String billNo,
                                     @Param("startDate") LocalDate startDate,
                                     @Param("endDate") LocalDate endDate,
                                     Pageable pageable);

    /** 成交日期含首尾两天；未填写实收的账单仍计入笔数。 */
    @Query("""
            select count(b) as billCount, coalesce(sum(b.actualAmount), 0) as actualAmount
            from StoreSalesBill b
            where b.purchaseDate between :startDate and :endDate
            """)
    SalesTotals summarizeSales(@Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);

    interface SalesTotals {
        long getBillCount();
        BigDecimal getActualAmount();
    }
}

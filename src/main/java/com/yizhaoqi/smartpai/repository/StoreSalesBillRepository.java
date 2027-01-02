package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreSalesBill;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

public interface StoreSalesBillRepository extends JpaRepository<StoreSalesBill, Long>, StoreIdentifierLookup {

    List<StoreSalesBill> findAllByOrderByPurchaseDateDescCreatedAtDesc();

    List<StoreSalesBill> findByCustomerPhoneOrderByPurchaseDateDescCreatedAtDesc(String customerPhone);

    @Query("""
            select bill from StoreSalesBill bill
            where (:customerPhone is null or bill.customerPhone = :customerPhone)
              and (:customerName is null or lower(bill.customerName) like lower(concat('%', :customerName, '%')))
              and (:billNo is null or (
                (:useBillNoIndex = false or bill.billNo = lower(:billNo))
                and lower(bill.billNo) = lower(:billNo)
              ))
              and (:startDate is null or bill.purchaseDate >= :startDate)
              and (:endDate is null or bill.purchaseDate <= :endDate)
            order by bill.purchaseDate desc, bill.createdAt desc
            """)
    List<StoreSalesBill> searchBills(@Param("customerPhone") String customerPhone,
                                     @Param("customerName") String customerName,
                                     @Param("billNo") String billNo,
                                     @Param("useBillNoIndex") boolean useBillNoIndex,
                                     @Param("startDate") LocalDate startDate,
                                     @Param("endDate") LocalDate endDate,
                                     Pageable pageable);

    default List<StoreSalesBill> searchBills(String customerPhone, String customerName, String billNo,
                                            LocalDate startDate, LocalDate endDate, Pageable pageable) {
        return searchBills(customerPhone, customerName, billNo, supportsIndexedEquality("store_sales_bill.bill_no"),
                startDate, endDate, pageable);
    }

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

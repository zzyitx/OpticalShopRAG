package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.repository.StoreInventoryStockRepository;
import com.yizhaoqi.smartpai.repository.StoreProductRepository;
import com.yizhaoqi.smartpai.repository.StoreSalesBillRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 聚合门店看板展示的商品、库存风险和当日销售核心指标。
 */
@Service
public class StoreDashboardService {

    private final StoreProductRepository productRepository;
    private final StoreInventoryStockRepository stockRepository;
    private final StoreSalesBillRepository salesBillRepository;

    public StoreDashboardService(StoreProductRepository productRepository,
                                 StoreInventoryStockRepository stockRepository,
                                 StoreSalesBillRepository salesBillRepository) {
        this.productRepository = productRepository;
        this.stockRepository = stockRepository;
        this.salesBillRepository = salesBillRepository;
    }

    @Transactional(readOnly = true)
    public StoreDashboardView getSummary() {
        LocalDate today = LocalDate.now();
        // 库存风险取当前快照，只有销售额和账单数限定为今天。
        StoreInventoryStockRepository.RiskCounts risks = stockRepository.countRisks();
        StoreSalesBillRepository.SalesTotals sales = salesBillRepository.summarizeSales(today, today);

        return new StoreDashboardView(
                productRepository.count(),
                risks.getLowStockCount() + risks.getOutOfStockCount(),
                sales.getBillCount(),
                sales.getActualAmount()
        );
    }

    public record StoreDashboardView(
            long productCount,
            long riskStockCount,
            long todayBillCount,
            BigDecimal todayActualAmount
    ) {
    }
}

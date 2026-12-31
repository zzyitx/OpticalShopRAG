package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.StoreInventoryStock;
import com.yizhaoqi.smartpai.model.StoreProduct;
import com.yizhaoqi.smartpai.model.StoreSalesBill;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@Import({StoreDashboardService.class, StoreQueryService.class})
class StoreDashboardServiceTest {

    @Autowired
    private EntityManager em;
    @Autowired
    private StoreDashboardService service;
    @Autowired
    private StoreQueryService queries;

    @Test
    void dashboardReadsEachTableOnceAndCountsBillsWithMissingAmounts() {
        LocalDate today = LocalDate.now();
        StoreProduct product = new StoreProduct();
        product.setSku("FRAME-1");
        product.setName("镜框");
        product.setCategory(StoreProduct.ProductCategory.FRAME);
        product.setUnit(StoreProduct.ProductUnit.PIECE);
        product.setSafeStock(2);
        product.setStatus(StoreProduct.ProductStatus.ENABLED);
        em.persist(product);
        stock("FRAME-1", StoreInventoryStock.StockStatus.LOW_STOCK);
        stock("FRAME-2", StoreInventoryStock.StockStatus.OUT_OF_STOCK);
        stock("FRAME-3", StoreInventoryStock.StockStatus.DISABLED);
        bill("A", today, "1299.00");
        bill("B", today, null);
        bill("C", today.minusDays(1), "50.00");
        Statistics stats = startCounting();

        var view = service.getSummary();

        assertEquals(1L, view.productCount());
        assertEquals(2L, view.riskStockCount());
        assertEquals(2L, view.todayBillCount());
        assertEquals(new BigDecimal("1299.00"), view.todayActualAmount());
        assertEquals(3, stats.getPrepareStatementCount());
    }

    @Test
    void storeStatsReadBothDateBoundariesAndKeepRiskCountsSeparate() {
        LocalDate start = LocalDate.of(2026, 6, 1);
        LocalDate end = start.plusDays(29);
        bill("A", start, "1200.45");
        bill("B", end, "98.55");
        bill("C", end.plusDays(1), "8.00");
        stock("A", StoreInventoryStock.StockStatus.LOW_STOCK);
        stock("B", StoreInventoryStock.StockStatus.LOW_STOCK);
        stock("C", StoreInventoryStock.StockStatus.OUT_OF_STOCK);
        stock("D", StoreInventoryStock.StockStatus.NORMAL);
        Statistics stats = startCounting();

        var result = queries.queryStoreStats(new StoreQueryService.StoreStatsQuery(start, end, "summary"));

        assertEquals("store_business_stats", result.source());
        assertEquals(new StoreQueryService.StoreStatsView(start, end, 2, new BigDecimal("1299.00"), 2, 1, "summary"),
                result.data().get(0));
        assertEquals(1, result.recordCount());
        assertEquals(1, result.limit());
        assertFalse(result.truncated());
        assertTrue(result.content().contains("来源：门店经营统计"));
        assertEquals(2, stats.getPrepareStatementCount());
    }

    @Test
    void emptyTablesReturnZeros() {
        var view = service.getSummary();
        assertEquals(0, view.riskStockCount());
        assertEquals(0, view.todayBillCount());
        assertEquals(0, view.todayActualAmount().signum());
    }

    @Test
    void caseSensitiveColumnsKeepCaseInsensitiveLookupsAndCombinedFilters() {
        String sku = "Frame-A";
        LocalDate day = LocalDate.of(2026, 6, 30);
        StoreProduct product = new StoreProduct();
        product.setSku(sku);
        product.setName("镜架");
        product.setCategory(StoreProduct.ProductCategory.FRAME);
        product.setUnit(StoreProduct.ProductUnit.PIECE);
        product.setSafeStock(2);
        product.setStatus(StoreProduct.ProductStatus.ENABLED);
        em.persist(product);
        stock(sku, StoreInventoryStock.StockStatus.LOW_STOCK);
        bill("Sale-A", day, "199.00");
        em.flush();
        em.clear();

        assertEquals(sku, queries.queryProducts(new StoreQueryService.ProductQuery(
                " frAME-a ", "镜架", null, null, StoreProduct.ProductCategory.FRAME, 1)).data().get(0).sku());
        assertEquals(0, queries.queryProducts(new StoreQueryService.ProductQuery(
                "frame-a", null, null, null, StoreProduct.ProductCategory.LENS, 1)).recordCount());
        assertEquals("镜架", queries.queryInventory(new StoreQueryService.InventoryQuery(
                "frame-A", StoreInventoryStock.StockStatus.LOW_STOCK, true, 1)).data().get(0).productName());
        assertEquals(0, queries.queryInventory(new StoreQueryService.InventoryQuery(
                "frame-A", StoreInventoryStock.StockStatus.NORMAL, false, 1)).recordCount());
        assertEquals("Sale-A", queries.querySalesBills(new StoreQueryService.SalesBillQuery(
                "13800000000", "客户", "sale-a", day, day, 1)).data().get(0).billNo());
        assertEquals(0, queries.querySalesBills(new StoreQueryService.SalesBillQuery(
                "missing", null, "sale-a", day, day, 1)).recordCount());
    }

    private Statistics startCounting() {
        em.flush();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }

    private void stock(String sku, StoreInventoryStock.StockStatus status) {
        StoreInventoryStock stock = new StoreInventoryStock();
        stock.setProductSku(sku);
        stock.setWarehouseCode("DEFAULT");
        stock.setCurrentQuantity(1);
        stock.setAvailableQuantity(1);
        stock.setSafeStock(2);
        stock.setStatus(status);
        em.persist(stock);
    }

    private void bill(String number, LocalDate date, String amount) {
        StoreSalesBill bill = new StoreSalesBill();
        bill.setBillNo(number);
        bill.setCustomerName("测试客户");
        bill.setCustomerPhone("13800000000");
        bill.setPurchaseDate(date);
        bill.setActualAmount(amount == null ? null : new BigDecimal(amount));
        em.persist(bill);
    }
}

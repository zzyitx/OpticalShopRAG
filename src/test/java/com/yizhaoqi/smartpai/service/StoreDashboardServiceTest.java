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
import java.util.List;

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
        product("FRAME-1", StoreProduct.ProductStatus.ENABLED);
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
    void inventoryLooksUpNamesOnceWithoutLoadingProductEntities() {
        product("A", StoreProduct.ProductStatus.DISABLED);
        product("B", StoreProduct.ProductStatus.ENABLED);
        var low = StoreInventoryStock.StockStatus.LOW_STOCK;
        stock("A", low, "EAST", 4, 6);
        stock("B", low, "EAST", 2, 6);
        stock("A", low, "WEST", 1, 6);
        stock("a", low, "NORTH", 3, 6);
        stock("MISSING", low, "WEST", 5, 6);
        Statistics stats = startCounting();
        em.clear();

        var result = queries.queryInventory(new StoreQueryService.InventoryQuery(null, low, true, 10));

        assertEquals(List.of(
                new StoreQueryService.InventoryView("A", "镜框", "WEST", 1, 1, 6, low, null, null),
                new StoreQueryService.InventoryView("B", "镜框", "EAST", 2, 2, 6, low, null, null),
                new StoreQueryService.InventoryView("a", null, "NORTH", 3, 3, 6, low, null, null),
                new StoreQueryService.InventoryView("A", "镜框", "EAST", 4, 4, 6, low, null, null),
                new StoreQueryService.InventoryView("MISSING", null, "WEST", 5, 5, 6, low, null, null)
        ), result.data());
        assertTrue(result.content().contains("MISSING -，现存：5"));
        assertEquals(2, stats.getPrepareStatementCount());
        assertEquals(0, stats.getEntityStatistics(StoreProduct.class.getName()).getLoadCount());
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

    private Statistics startCounting() {
        em.flush();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }

    private void product(String sku, StoreProduct.ProductStatus status) {
        StoreProduct product = new StoreProduct();
        product.setSku(sku);
        product.setName("镜框");
        product.setCategory(StoreProduct.ProductCategory.FRAME);
        product.setUnit(StoreProduct.ProductUnit.PIECE);
        product.setSafeStock(2);
        product.setStatus(status);
        em.persist(product);
    }

    private void stock(String sku, StoreInventoryStock.StockStatus status) {
        stock(sku, status, "DEFAULT", 1, 2);
    }

    private void stock(String sku, StoreInventoryStock.StockStatus status, String warehouse, int quantity, int safeStock) {
        StoreInventoryStock stock = new StoreInventoryStock();
        stock.setProductSku(sku);
        stock.setWarehouseCode(warehouse);
        stock.setCurrentQuantity(quantity);
        stock.setAvailableQuantity(quantity);
        stock.setSafeStock(safeStock);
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

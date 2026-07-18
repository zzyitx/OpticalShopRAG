package com.yizhaoqi.smartpai.repository;

import com.yizhaoqi.smartpai.model.StoreInventoryStock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.Executors.newFixedThreadPool;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StoreInventoryStockRepositoryTest {

    private static final Duration WAIT_TIMEOUT = Duration.ofSeconds(5);
    private static final String WAREHOUSE_CODE = "DEFAULT";

    @Autowired
    private StoreInventoryStockRepository stockRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void clearStocks() {
        inNewTransaction(() -> {
            stockRepository.deleteAllInBatch();
            return null;
        });
    }

    @Test
    void ensureStockRowMustNotOverwriteExistingInventoryFields() {
        LocalDateTime lastInboundAt = LocalDateTime.of(2026, 7, 1, 9, 30);
        LocalDateTime lastOutboundAt = LocalDateTime.of(2026, 7, 2, 10, 45);
        StoreInventoryStock existing = inNewTransaction(() -> {
            StoreInventoryStock stock = stock("SKU-EXISTING", 7);
            stock.setAvailableQuantity(6);
            stock.setSafeStock(3);
            stock.setStatus(StoreInventoryStock.StockStatus.DISABLED);
            stock.setLastInboundAt(lastInboundAt);
            stock.setLastOutboundAt(lastOutboundAt);
            return stockRepository.saveAndFlush(stock);
        });

        int inserted = inNewTransaction(() -> stockRepository.ensureStockRowExists(
                "SKU-EXISTING", WAREHOUSE_CODE));

        StoreInventoryStock reloaded = inNewTransaction(() -> stockRepository
                .findByProductSkuAndWarehouseCode("SKU-EXISTING", WAREHOUSE_CODE)
                .orElseThrow());
        assertEquals(0, inserted, "已有库存行必须走 INSERT IGNORE 的无更新分支");
        assertEquals(existing.getId(), reloaded.getId());
        assertEquals(7, reloaded.getCurrentQuantity());
        assertEquals(6, reloaded.getAvailableQuantity());
        assertEquals(3, reloaded.getSafeStock());
        assertEquals(StoreInventoryStock.StockStatus.DISABLED, reloaded.getStatus());
        assertEquals(lastInboundAt, reloaded.getLastInboundAt());
        assertEquals(lastOutboundAt, reloaded.getLastOutboundAt());
        assertEquals(existing.getUpdatedAt(), reloaded.getUpdatedAt());
    }

    @Test
    void concurrentEnsureAndLockForSameNewSkuMustSerializeIntoOneStockRow() throws Exception {
        CountDownLatch transactionsReady = new CountDownLatch(2);
        CountDownLatch startEnsure = new CountDownLatch(1);
        ThreadPoolExecutor executor = (ThreadPoolExecutor) newFixedThreadPool(2);
        assertEquals(2, executor.prestartAllCoreThreads(), "并发库存测试必须预启动两个工作线程");
        Future<Integer> firstTransaction = null;
        Future<Integer> secondTransaction = null;

        try {
            firstTransaction = executor.submit(() -> ensureLockAndIncrease(
                    "SKU-CONCURRENT-NEW", transactionsReady, startEnsure));
            secondTransaction = executor.submit(() -> ensureLockAndIncrease(
                    "SKU-CONCURRENT-NEW", transactionsReady, startEnsure));
            assertTrue(transactionsReady.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "两个事务未在限定时间内准备完成");
            startEnsure.countDown();

            List<Integer> quantitiesBefore = List.of(
                            firstTransaction.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                            secondTransaction.get(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
                    .stream()
                    .sorted()
                    .toList();
            assertEquals(List.of(0, 1), quantitiesBefore, "两个事务必须在同一库存行上串行累加");

            StoreInventoryStock stock = inNewTransaction(() -> stockRepository
                    .findByProductSkuAndWarehouseCode("SKU-CONCURRENT-NEW", WAREHOUSE_CODE)
                    .orElseThrow());
            assertEquals(1, stockRepository.count(), "同一 SKU 和仓库最终只能存在一行库存");
            assertEquals(2, stock.getCurrentQuantity());
            assertEquals(2, stock.getAvailableQuantity());
        } finally {
            startEnsure.countDown();
            if (firstTransaction != null && !firstTransaction.isDone()) {
                firstTransaction.cancel(true);
            }
            if (secondTransaction != null && !secondTransaction.isDone()) {
                secondTransaction.cancel(true);
            }
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "并发库存测试线程池未在限定时间内结束");
        }
    }

    private int ensureLockAndIncrease(String productSku,
                                      CountDownLatch transactionsReady,
                                      CountDownLatch startEnsure) {
        return inNewTransaction(() -> {
            transactionsReady.countDown();
            assertTrue(startEnsure.await(WAIT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS),
                    "事务等待并发放行超时");
            stockRepository.ensureStockRowExists(productSku, WAREHOUSE_CODE);
            StoreInventoryStock stock = stockRepository
                    .findByProductSkuAndWarehouseCodeForUpdate(productSku, WAREHOUSE_CODE)
                    .orElseThrow();
            int before = stock.getCurrentQuantity();
            stock.setCurrentQuantity(before + 1);
            stock.setAvailableQuantity(before + 1);
            stock.setStatus(StoreInventoryStock.StockStatus.NORMAL);
            stockRepository.saveAndFlush(stock);
            return before;
        });
    }

    private StoreInventoryStock stock(String productSku, int quantity) {
        StoreInventoryStock stock = new StoreInventoryStock();
        stock.setProductSku(productSku);
        stock.setWarehouseCode(WAREHOUSE_CODE);
        stock.setCurrentQuantity(quantity);
        stock.setAvailableQuantity(quantity);
        stock.setSafeStock(0);
        stock.setStatus(quantity == 0
                ? StoreInventoryStock.StockStatus.OUT_OF_STOCK
                : StoreInventoryStock.StockStatus.NORMAL);
        return stock;
    }

    private <T> T inNewTransaction(java.util.concurrent.Callable<T> callback) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
        return template.execute(status -> {
            try {
                return callback.call();
            } catch (RuntimeException | Error exception) {
                throw exception;
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }
}

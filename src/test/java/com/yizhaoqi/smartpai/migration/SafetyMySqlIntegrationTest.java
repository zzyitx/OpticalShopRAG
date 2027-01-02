package com.yizhaoqi.smartpai.migration;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.StoreInventoryStock;
import com.yizhaoqi.smartpai.model.StoreProduct;
import com.yizhaoqi.smartpai.repository.StoreInventoryStockRepository;
import com.yizhaoqi.smartpai.service.StoreInventoryService;
import com.yizhaoqi.smartpai.service.StoreQueryService;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 在真实 MySQL 上验证迁移、唯一约束和服务事务；仅创建、清理本类生成的临时 schema。
 * 使用 -Dsafety.mysql.url=jdbc:mysql://127.0.0.1:13306/safety_integration 显式开启。
 * 普通 H2 测试不会被冒充为 MySQL 迁移证据，CI 必须单独运行此测试类。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "safety.mysql.url", matches = "jdbc:mysql:.*")
class SafetyMySqlIntegrationTest {
    private final List<String> createdSchemas = new ArrayList<>();
    private final String user = System.getProperty("safety.mysql.user", "root");
    private final String password = System.getProperty("safety.mysql.password", "");
    private ConfigurableApplicationContext context;
    private JdbcTemplate jdbc;
    private StoreInventoryService inventory;
    private StoreInventoryStockRepository stocks;
    private TransactionTemplate tx;
    private String schemaUrl;

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = StoreProduct.class)
    @EnableJpaRepositories(basePackages = "com.yizhaoqi.smartpai.repository")
    @Import({StoreInventoryService.class, StoreQueryService.class})
    static class DatabaseConfiguration {
    }

    @BeforeAll
    void migrateAndValidateProductionEntities() throws Exception {
        schemaUrl = createSchema();
        var migrated = flyway(schemaUrl, false).migrate();
        assertEquals(2, migrated.migrationsExecuted, "空库必须实际执行 V1 和 V2");
        // 只装配生产实体、真实仓库及库存服务，不扫描测试实体或启动外部消息/对象存储服务。
        context = new SpringApplicationBuilder(DatabaseConfiguration.class)
                .web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + schemaUrl,
                        "--spring.datasource.username=" + user,
                        "--spring.datasource.password=" + password,
                        "--spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                        "--spring.jpa.hibernate.ddl-auto=validate",
                        "--spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.MySQLDialect",
                        "--spring.jpa.show-sql=false", "--spring.flyway.enabled=true",
                        "--spring.flyway.baseline-on-migrate=false",
                        "--spring.main.banner-mode=off");
        jdbc = context.getBean(JdbcTemplate.class);
        inventory = context.getBean(StoreInventoryService.class);
        stocks = context.getBean(StoreInventoryStockRepository.class);
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    @AfterAll
    void removeOnlyOwnedSchemas() throws Exception {
        if (context != null) context.close();
        // schema 名称仅来自本类 UUID，不接受外部传入的删除目标。
        try (Connection connection = adminConnection(); var statement = connection.createStatement()) {
            for (String schema : createdSchemas) {
                assertTrue(schema.matches("safety_it_[a-f0-9]{32}"));
                statement.execute("DROP DATABASE `" + schema + "`");
            }
        }
    }

    @Test
    void emptySchemaRunsBothMigrationsAndValidatesAllProductionEntities() {
        assertEquals(29, context.getBean(EntityManagerFactory.class).getMetamodel().getEntities().size());
        assertEquals(29, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name <> 'flyway_schema_history'
                """, Integer.class));
        assertEquals(List.of("1", "2"), jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank", String.class));
        assertEquals(0, flyway(schemaUrl, false).migrate().migrationsExecuted, "重启不能重放迁移");
        assertTrue(flyway(schemaUrl, false).validateWithResult().validationSuccessful);
    }

    @Test
    void auditedLegacySchemaPreservesHistoryAndRequiresExplicitBaseline() throws Exception {
        String url = createSchema();
        Flyway.configure().dataSource(url, user, password).target("1").load().migrate();
        JdbcTemplate legacy = jdbc(url);
        legacy.update(ledgerInsert(false), "legacy", "INBOUND_ORDER", null);
        legacy.execute("DROP TABLE flyway_schema_history");
        assertThrows(org.flywaydb.core.api.FlywayException.class, () -> flyway(url, false).migrate(),
                "未审核的非空库必须拒绝自动接管");
        assertEquals(1, flyway(url, true).migrate().migrationsExecuted);
        assertEquals(List.of("BASELINE", "SQL"), legacy.queryForList(
                "SELECT type FROM flyway_schema_history ORDER BY installed_rank", String.class));
        assertEquals(1, legacy.queryForObject(
                "SELECT COUNT(*) FROM store_inventory_ledger WHERE source_item_id IS NULL", Integer.class));
        assertEquals(0, flyway(url, false).migrate().migrationsExecuted);
    }

    @Test
    void ledgerUniqueKeyRejectsReplayButAllowsDifferentSourcesAndHistoricalNulls() {
        jdbc.update(ledgerInsert(true), "unique", "INBOUND_ORDER", 900001L);
        assertThrows(org.springframework.dao.DuplicateKeyException.class,
                () -> jdbc.update(ledgerInsert(true), "unique", "INBOUND_ORDER", 900001L));
        jdbc.update(ledgerInsert(true), "unique", "OUTBOUND_ORDER", 900001L);
        jdbc.update(ledgerInsert(true), "unique", "INBOUND_ORDER", null);
        jdbc.update(ledgerInsert(true), "unique", "INBOUND_ORDER", null);
        assertEquals(4, ledgerCount("unique"));
    }

    @Test
    void ensureExistingStockTakesExclusiveLockBeforeReadAndPreservesEveryField() throws Exception {
        String sku = product("exclusive");
        seedStock(sku, 12);
        jdbc.update("""
                UPDATE store_inventory_stock SET available_quantity=9, safe_stock=3, status='DISABLED',
                    last_inbound_at='2026-01-01 01:00:00', last_outbound_at='2026-01-02 02:00:00',
                    updated_at='2026-01-03 03:00:00' WHERE product_sku=?
                """, sku);
        Map<String, Object> before = jdbc.queryForMap("SELECT * FROM store_inventory_stock WHERE product_sku=?", sku);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = executor.submit(() -> tx.execute(status -> {
                stocks.ensureStockRowExists(sku, "DEFAULT");
                locked.countDown();
                await(release);
                return null;
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));
            Future<?> second = executor.submit(() -> tx.execute(status -> {
                secondStarted.countDown();
                stocks.ensureStockRowExists(sku, "DEFAULT");
                return null;
            }));
            assertTrue(secondStarted.await(10, TimeUnit.SECONDS));
            // 确认补行操作在事务结束前保持锁；多等待者共享锁升级场景由下方受控排队测试验证。
            assertThrows(TimeoutException.class, () -> second.get(600, TimeUnit.MILLISECONDS));
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
        }
        assertEquals(before, jdbc.queryForMap("SELECT * FROM store_inventory_stock WHERE product_sku=?", sku));
    }

    @Test
    void waitingInboundsDoNotDeadlockWhenStockWriteLockIsReleased() throws Exception {
        String sku = product("queued");
        seedStock(sku, 10);
        long a = inbound(2, sku), b = inbound(3, sku);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(3);
        try {
            Future<?> owner = executor.submit(() -> tx.execute(status -> {
                stocks.findByProductSkuAndWarehouseCodeForUpdate(sku, "DEFAULT").orElseThrow();
                locked.countDown();
                await(release);
                return null;
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));
            Future<Integer> first = executor.submit(() -> confirmInbound(a));
            Future<Integer> second = executor.submit(() -> confirmInbound(b));
            // 等数据库确认两个事务都在排队，再释放旧写锁；避免仅靠线程启动同时性掩盖共享锁升级缺陷。
            int waiting = 0;
            for (int attempt = 0; attempt < 100 && waiting < 2; attempt++) {
                waiting = jdbc.queryForObject("""
                        SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                        JOIN performance_schema.data_locks l
                          ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID AND w.ENGINE=l.ENGINE
                        WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='store_inventory_stock'
                        """, Integer.class);
                if (waiting < 2) Thread.sleep(50);
            }
            assertTrue(waiting >= 2, "两个入库事务必须实际等待库存写锁");
            release.countDown();
            owner.get(10, TimeUnit.SECONDS);
            assertEquals(200, first.get(10, TimeUnit.SECONDS));
            assertEquals(200, second.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS));
        }
        assertEquals(15, quantity(sku));
        assertEquals(2, ledgerCount(sku));
    }

    @Test
    void duplicateInboundAndOutboundConfirmationsChangeStockOnce() throws Exception {
        String sku = product("duplicate");
        long inbound = inbound(7, sku);
        assertEquals(List.of(200, 409), concurrently(
                () -> confirmInbound(inbound), () -> confirmInbound(inbound)).stream().sorted().toList());
        assertEquals(7, quantity(sku));
        assertEquals(1, ledgerCount(sku));
        long outbound = outbound(2, sku);
        assertEquals(List.of(200, 409), concurrently(
                () -> confirmOutbound(outbound), () -> confirmOutbound(outbound)).stream().sorted().toList());
        assertEquals(5, quantity(sku));
        assertEquals(2, ledgerCount(sku));
        assertEquals(List.of(0, 7), jdbc.queryForList(
                "SELECT quantity_before FROM store_inventory_ledger WHERE product_sku=? ORDER BY id", Integer.class, sku));
        assertEquals(List.of(7, 5), jdbc.queryForList(
                "SELECT quantity_after FROM store_inventory_ledger WHERE product_sku=? ORDER BY id", Integer.class, sku));
    }

    @Test
    void threeFirstInboundsAndTwoExistingInboundsAllAccumulate() throws Exception {
        String sku = product("first");
        long a = inbound(2, sku), b = inbound(3, sku), c = inbound(5, sku);
        assertEquals(List.of(200, 200, 200), concurrently(
                () -> confirmInbound(a), () -> confirmInbound(b), () -> confirmInbound(c)));
        assertEquals(10, quantity(sku));
        long d = inbound(7, sku), e = inbound(11, sku);
        assertEquals(List.of(200, 200), concurrently(() -> confirmInbound(d), () -> confirmInbound(e)));
        assertEquals(28, quantity(sku));
        assertEquals(5, ledgerCount(sku));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM store_inventory_stock WHERE product_sku=?", Integer.class, sku));
    }

    @Test
    void oppositeSkuOrdersAcrossInboundAndOutboundDoNotDeadlock() throws Exception {
        String a = product("order-a"), b = product("order-b");
        seedStock(a, 20);
        seedStock(b, 20);
        long i1 = inbound(2, b, a), i2 = inbound(3, a, b);
        long o1 = outbound(4, a, b), o2 = outbound(5, b, a);
        assertEquals(List.of(200, 200, 200, 200), concurrently(
                () -> confirmInbound(i1), () -> confirmInbound(i2),
                () -> confirmOutbound(o1), () -> confirmOutbound(o2)));
        assertEquals(16, quantity(a));
        assertEquals(16, quantity(b));
        assertEquals(4, ledgerCount(a));
        assertEquals(4, ledgerCount(b));
    }

    @Test
    void insufficientSecondSkuRollsBackWholeOrderAndFirstLedger() {
        String a = product("rollback-a"), b = product("rollback-b");
        seedStock(a, 10);
        seedStock(b, 1);
        long id = outbound(3, a, b);
        CustomException failure = assertThrows(CustomException.class, () -> inventory.confirmOutbound(id, "test"));
        assertEquals("STORE_INVENTORY_NOT_ENOUGH", failure.getMessage());
        assertEquals(10, quantity(a));
        assertEquals(1, quantity(b));
        assertEquals(0, ledgerCount(a));
        assertEquals(0, ledgerCount(b));
        assertEquals("DRAFT", jdbc.queryForObject("SELECT status FROM store_outbound_order WHERE id=?", String.class, id));
    }

    @Test
    void exactStoreLookupsAvoidScanningUnrelatedRows() {
        var queries = context.getBean(StoreQueryService.class);
        LocalDate day = LocalDate.of(2026, 6, 30);
        tx.executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            for (int i = 0; i < 64; i++) {
                String sku = "Fráme-𐐀-" + i;
                jdbc.update("""
                        INSERT INTO store_product (sku, name, category, unit, safe_stock, status)
                        VALUES (?, '镜架', 'FRAME', 'PIECE', 0, 'ENABLED')
                        """, sku);
                seedStock(sku, 1);
                jdbc.update("""
                        INSERT INTO store_sales_bill (bill_no, customer_name, customer_phone, purchase_date)
                        VALUES (?, '测试顾客', 'TEST', ?)
                        """, sku, day);
            }
            // 同一事务内比较会话计数，避免把其他连接的读或墙钟抖动计入断言。
            long before = sequentialReads();
            String lookup = " fRAME-𐐨-41 ";
            assertEquals(1, queries.queryProducts(new StoreQueryService.ProductQuery(
                    lookup, "镜架", null, null, StoreProduct.ProductCategory.FRAME, 10)).recordCount());
            assertEquals(1, queries.queryInventory(new StoreQueryService.InventoryQuery(
                    lookup, null, false, 10)).recordCount());
            assertEquals(1, inventory.listStocks(new StoreInventoryService.StockListQuery(
                    lookup, null, 0, 10)).size());
            assertEquals(1, queries.querySalesBills(new StoreQueryService.SalesBillQuery(
                    null, "顾客", lookup, day, day, 10)).recordCount());
            long reads = sequentialReads() - before;
            assertTrue(reads < 32, "单条精确查询不应顺序读取整表或整段日期范围，实际读取 " + reads);

            // 不带精确编号的查询允许扫过更多行，单独检查原有关键词、状态和手机号筛选。
            assertEquals("Fráme-𐐀-41", queries.queryProducts(new StoreQueryService.ProductQuery(
                    null, "RAME-𐐨-41", null, null, null, 10)).data().get(0).sku());
            assertEquals(10, queries.queryInventory(new StoreQueryService.InventoryQuery(
                    null, StoreInventoryStock.StockStatus.NORMAL, false, 10)).recordCount());
            assertEquals(10, queries.querySalesBills(new StoreQueryService.SalesBillQuery(
                    "TEST", null, "  ", day, day, 10)).recordCount());
            assertEquals(0, queries.querySalesBills(new StoreQueryService.SalesBillQuery(
                    "OTHER", null, null, day, day, 10)).recordCount());
        });
    }

    private long sequentialReads() {
        return jdbc.queryForList("""
                SHOW SESSION STATUS WHERE Variable_name IN ('Handler_read_rnd_next', 'Handler_read_next')
                """).stream().mapToLong(row -> Long.parseLong(row.get("Value").toString())).sum();
    }

    private String createSchema() throws Exception {
        String schema = "safety_it_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = adminConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        }
        createdSchemas.add(schema);
        String base = System.getProperty("safety.mysql.url").split("\\?", 2)[0];
        return base.substring(0, base.lastIndexOf('/') + 1) + schema
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai";
    }

    private Connection adminConnection() throws Exception {
        return DriverManager.getConnection(System.getProperty("safety.mysql.url"), user, password);
    }

    private Flyway flyway(String url, boolean baseline) {
        return Flyway.configure().dataSource(url, user, password).baselineOnMigrate(baseline)
                .baselineVersion("1").validateMigrationNaming(true).load();
    }

    private JdbcTemplate jdbc(String url) {
        return new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    }

    private String ledgerInsert(boolean sourceId) {
        // V1 历史数据没有 source_item_id；将第三个占位参数放在 remark 以保持同一套测试输入。
        return "INSERT INTO store_inventory_ledger (product_sku, warehouse_code, change_type, business_order_no, "
                + "quantity_before, change_quantity, quantity_after, operated_at, operation_source, "
                + (sourceId ? "source_item_id" : "remark")
                + ") VALUES (?, 'DEFAULT', 'INBOUND', 'test', 0, 1, 1, NOW(6), ?, ?)";
    }

    private String product(String label) {
        String sku = label + "-" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("""
                INSERT INTO store_product (sku, name, category, unit, safe_stock, status)
                VALUES (?, ?, 'FRAME', 'PIECE', 0, 'ENABLED')
                """, sku, sku);
        return sku;
    }

    private void seedStock(String sku, int quantity) {
        jdbc.update("""
                INSERT INTO store_inventory_stock
                    (product_sku, warehouse_code, current_quantity, available_quantity, safe_stock, status)
                VALUES (?, 'DEFAULT', ?, ?, 0, 'NORMAL')
                """, sku, quantity, quantity);
    }

    private long inbound(int quantity, String... skus) {
        return inventory.createInbound(new StoreInventoryService.InboundOrderCreateRequest(null, null, null,
                Arrays.stream(skus).map(sku -> new StoreInventoryService.InboundItemRequest(sku, sku, quantity, BigDecimal.ONE))
                        .toList()), "test").id();
    }

    private long outbound(int quantity, String... skus) {
        return inventory.createOutbound(new StoreInventoryService.OutboundOrderCreateRequest(null, null, null,
                Arrays.stream(skus).map(sku -> new StoreInventoryService.OutboundItemRequest(sku, sku, quantity, BigDecimal.ONE))
                        .toList()), "test").id();
    }

    private int confirmInbound(long id) {
        return result(() -> inventory.confirmInbound(id, "test"));
    }

    private int confirmOutbound(long id) {
        return result(() -> inventory.confirmOutbound(id, "test"));
    }

    private int result(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (CustomException exception) {
            assertEquals(HttpStatus.CONFLICT, exception.getStatus());
            return exception.getStatus().value();
        }
    }

    private int quantity(String sku) {
        return jdbc.queryForObject("SELECT current_quantity FROM store_inventory_stock WHERE product_sku=?", Integer.class, sku);
    }

    private int ledgerCount(String sku) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM store_inventory_ledger WHERE product_sku=?", Integer.class, sku);
    }

    @SafeVarargs
    private List<Integer> concurrently(Callable<Integer>... calls) throws Exception {
        var executor = Executors.newFixedThreadPool(calls.length);
        CountDownLatch ready = new CountDownLatch(calls.length);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (Callable<Integer> call : calls) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    await(start);
                    return call.call();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            List<Integer> outcomes = new ArrayList<>();
            for (Future<Integer> future : futures) outcomes.add(future.get(20, TimeUnit.SECONDS));
            return outcomes;
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(Duration.ofSeconds(15).toMillis(), TimeUnit.MILLISECONDS));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}

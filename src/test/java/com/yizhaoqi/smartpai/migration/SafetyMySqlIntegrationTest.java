package com.yizhaoqi.smartpai.migration;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.StoreProduct;
import com.yizhaoqi.smartpai.repository.StoreInventoryStockRepository;
import com.yizhaoqi.smartpai.service.StoreInventoryService;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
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
    @Import(StoreInventoryService.class)
    static class DatabaseConfiguration {
    }

    @BeforeAll
    void migrateAndValidateProductionEntities() throws Exception {
        schemaUrl = createSchema();
        var migrated = flyway(schemaUrl, false).migrate();
        assertEquals(4, migrated.migrationsExecuted, "空库必须实际执行 V1 至 V4");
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
    void emptySchemaRunsAllMigrationsAndValidatesAllProductionEntities() {
        assertEquals(29, context.getBean(EntityManagerFactory.class).getMetamodel().getEntities().size());
        assertEquals(29, jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema=DATABASE() AND table_name <> 'flyway_schema_history'
                """, Integer.class));
        assertEquals(List.of("1", "2", "3", "4"), jdbc.queryForList(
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
        legacy.update("""
                INSERT INTO file_upload (file_md5, user_id, status, total_size, is_public, actual_chunk_count)
                VALUES ('old', 'alice', 1, 100, 0, 0)
                """);
        legacy.execute("DROP TABLE flyway_schema_history");
        assertThrows(org.flywaydb.core.api.FlywayException.class, () -> flyway(url, false).migrate(),
                "未审核的非空库必须拒绝自动接管");
        assertEquals(3, flyway(url, true).migrate().migrationsExecuted);
        assertEquals(List.of("1 BASELINE", "2 SQL", "3 SQL", "4 SQL"), legacy.queryForList(
                "SELECT CONCAT(version, ' ', type) FROM flyway_schema_history WHERE success=1 ORDER BY installed_rank",
                String.class));
        assertEquals("COMPLETED", legacy.queryForObject("SELECT vectorization_status FROM file_upload", String.class));
        assertEquals(1, legacy.queryForObject(
                "SELECT COUNT(*) FROM store_inventory_ledger WHERE source_item_id IS NULL", Integer.class));
        assertEquals(0, flyway(url, false).migrate().migrationsExecuted);
    }

    @Test
    void v3IndexesDocumentChunksWithoutChangingExistingRowsOrHistory() throws Exception {
        String url = createSchema();
        Flyway.configure().dataSource(url, user, password).target("2").load().migrate();
        JdbcTemplate vectors = jdbc(url);
        // 历史数据允许同一用户重复分块，也允许多个用户分别上传同一文件。
        vectors.update("""
                INSERT INTO document_vectors (file_md5, user_id, chunk_id, text_content, is_public)
                VALUES ('shared', 'alice', 2, 'second', 0), ('shared', 'alice', 1, 'first', 0),
                       ('shared', 'alice', 1, 'duplicate', 0), ('shared', 'bob', 1, 'other user', 1)
                """);
        String rows = "SELECT * FROM document_vectors ORDER BY vector_id";
        String history = "SELECT * FROM flyway_schema_history WHERE version IN ('1', '2') ORDER BY installed_rank";
        var before = vectors.queryForList(rows);
        var previousMigrations = vectors.queryForList(history);

        Flyway v3 = Flyway.configure().dataSource(url, user, password).target("3").load();
        assertEquals(1, v3.migrate().migrationsExecuted);
        assertEquals(List.of("file_md5", "user_id", "chunk_id"), vectors.query("""
                SELECT column_name, non_unique, sub_part, is_visible, index_type
                FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND table_name='document_vectors'
                  AND index_name='idx_document_vectors_file_user_chunk'
                ORDER BY seq_in_index
                """, (rs, row) -> {
            assertEquals(1, rs.getInt("non_unique"));
            assertNull(rs.getObject("sub_part"), "索引必须覆盖完整列");
            assertEquals("YES", rs.getString("is_visible"));
            assertEquals("BTREE", rs.getString("index_type"));
            return rs.getString("column_name");
        }));
        assertEquals(before, vectors.queryForList(rows));
        assertEquals(previousMigrations, vectors.queryForList(history));
        assertEquals(List.of(1, 1, 2), vectors.queryForList("""
                SELECT chunk_id FROM document_vectors
                WHERE file_md5='shared' AND user_id='alice' ORDER BY chunk_id
                """, Integer.class));
        assertEquals(0, v3.migrate().migrationsExecuted, "V3 重启不能重建索引");
    }

    @Test
    void v4BackfillsOnlyCompletedUploadsWithEvidenceAndPreservesEveryOtherColumn() throws Exception {
        String url = createV3Schema();
        JdbcTemplate db = jdbc(url);
        db.update("""
                INSERT INTO file_upload (file_md5, user_id, total_size, is_public, status, vectorization_status,
                  actual_embedding_tokens, actual_chunk_count, estimated_embedding_tokens, estimated_chunk_count)
                VALUES ('tokens',  'a', 1, 0, 1, NULL,          0, NULL,    4,    2),
                       ('chunks',  'a', 2, 0, 1, NULL,       NULL,    0, NULL, NULL),
                       ('shared',  'a', 3, 1, 1, NULL,       NULL, NULL,   10, NULL),
                       ('shared',  'b', 4, 0, 1, NULL,       NULL, NULL,    0, NULL),
                       ('missing', 'a', 5, 0, 1, NULL,       NULL, NULL, NULL,    0),
                       ('bare',    'a', 6, 0, 1, NULL,       NULL, NULL, NULL, NULL),
                       ('shared',  'c', 7, 0, 1, NULL,       NULL, NULL, NULL, NULL),
                       ('unseen',  'a', 8, 0, 1, NULL,       NULL, NULL, NULL, NULL),
                       ('upload',  'a', 9, 0, 0, NULL,          1, NULL, NULL, NULL),
                       ('merge',   'a', 9, 0, 2, NULL,       NULL, NULL, NULL,    1),
                       ('unknown', 'a', 9, 0, 9, NULL,          1, NULL, NULL, NULL),
                       ('pending', 'a', 9, 0, 1, 'PENDING',     1, NULL, NULL, NULL),
                       ('busy',    'a', 9, 0, 1, 'PROCESSING',  1, NULL, NULL, NULL),
                       ('done',    'a', 9, 0, 1, 'COMPLETED',NULL, NULL,    1, NULL),
                       ('failed',  'a', 9, 0, 1, 'FAILED',      1, NULL, NULL, NULL),
                       ('custom',  'a', 9, 0, 1, 'CUSTOM',      1, NULL, NULL, NULL),
                       ('blank',   'a', 9, 0, 1, '',            1, NULL, NULL, NULL)
                """);
        db.update("""
                UPDATE file_upload SET vectorization_error_message='旧信息', org_tag='team', file_name='test.txt',
                  created_at='2025-01-01 12:34:56.123456', merged_at='2025-01-02 12:34:56.789012'
                """);
        db.update("""
                INSERT INTO document_vectors (file_md5, user_id, chunk_id, is_public)
                VALUES ('tokens', 'a', 1, 0), ('shared', 'a', 1, 1), ('shared', 'a', 1, 1), ('bare', 'a', 1, 0)
                """);
        String uploads = "SELECT * FROM file_upload ORDER BY id";
        String vectors = "SELECT * FROM document_vectors ORDER BY vector_id";
        String history = "SELECT * FROM flyway_schema_history WHERE version IN ('1','2','3') ORDER BY installed_rank";
        var expected = db.queryForList(uploads);
        var oldVectors = db.queryForList(vectors);
        var oldHistory = db.queryForList(history);
        // 仅前六行有足够证据。实际用量优先于切片，切片优先于估算，重复切片只算存在。
        for (var row : expected.subList(0, 6)) {
            switch (row.get("file_md5") + "/" + row.get("user_id")) {
                case "tokens/a", "chunks/a" -> {
                    row.put("vectorization_status", "COMPLETED");
                    row.put("vectorization_error_message", null);
                }
                case "shared/a", "bare/a" -> {
                    row.put("vectorization_status", "COMPLETED");
                    row.put("vectorization_error_message", "历史数据未统计实际 Tokens，可按需重试以回写实际向量化结果");
                }
                case "shared/b", "missing/a" -> {
                    row.put("vectorization_status", "FAILED");
                    row.put("vectorization_error_message", "历史向量化结果缺失，可点击重试向量化重新处理");
                }
                default -> fail("未列明的回填用例");
            }
        }

        assertEquals(1, flyway(url, false).migrate().migrationsExecuted);
        assertEquals(expected, db.queryForList(uploads));
        assertEquals(oldVectors, db.queryForList(vectors));
        assertEquals(oldHistory, db.queryForList(history));
        assertEquals(0, flyway(url, false).migrate().migrationsExecuted);
        // 直接重放同一 SQL，独立验证语句幂等性，避免仅测试 Flyway 的版本跳过机制。
        new ResourceDatabasePopulator(false, false, "UTF-8", new ClassPathResource(
                "db/migration/V4__backfill_legacy_vectorization_status.sql")).execute(db.getDataSource());
        assertEquals(expected, db.queryForList(uploads));
    }

    @Test
    void v4ChecksTheCurrentRowAfterWaitingForAnUploadLock() throws Exception {
        String url = createV3Schema();
        JdbcTemplate db = jdbc(url);
        db.update("""
                INSERT INTO file_upload (file_md5, user_id, total_size, is_public, status, actual_embedding_tokens)
                VALUES ('processing', 'a', 1, 0, 1, 10), ('merging', 'a', 1, 0, 1, 10)
                """);
        var executor = Executors.newSingleThreadExecutor();
        try (var connection = DriverManager.getConnection(url, user, password);
             var writer = connection.createStatement()) {
            connection.setAutoCommit(false);
            writer.executeUpdate("""
                    UPDATE file_upload SET vectorization_error_message='新写入',
                      vectorization_status=IF(file_md5='processing', 'PROCESSING', NULL),
                      status=IF(file_md5='merging', 2, 1)
                    """);
            var migration = executor.submit(() -> flyway(url, false).migrate());
            boolean waiting = false;
            for (int i = 0; i < 100 && !migration.isDone(); i++) {
                waiting = db.queryForObject("""
                        SELECT EXISTS(SELECT 1 FROM performance_schema.data_locks
                          WHERE OBJECT_SCHEMA=DATABASE() AND OBJECT_NAME='file_upload' AND LOCK_STATUS='WAITING')
                        """, Boolean.class);
                if (waiting) break;
                Thread.sleep(50);
            }
            assertTrue(waiting, "确认 V4 实际等待旧写事务的行锁");
            connection.commit();
            assertEquals(1, migration.get(15, TimeUnit.SECONDS).migrationsExecuted);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(15, TimeUnit.SECONDS));
        }
        assertEquals(List.of("processing/1/PROCESSING/新写入", "merging/2/NULL/新写入"), db.queryForList("""
                SELECT CONCAT(file_md5, '/', status, '/', IFNULL(vectorization_status, 'NULL'), '/',
                              vectorization_error_message) FROM file_upload ORDER BY id
                """, String.class));
    }

    @Test
    void v4DoesNotLeavePartialStatusChangesWhenTheSecondUpdateFails() throws Exception {
        String url = createV3Schema();
        JdbcTemplate db = jdbc(url);
        db.update("""
                INSERT INTO file_upload (file_md5, user_id, total_size, is_public, status,
                  actual_embedding_tokens, estimated_chunk_count, vectorization_error_message)
                VALUES ('actual', 'a', 1, 0, 1, 10, NULL, '旧信息'), ('estimate', 'a', 1, 0, 1, NULL, 1, '旧信息')
                """);
        db.execute("""
                CREATE TRIGGER fail_second BEFORE UPDATE ON file_upload FOR EACH ROW
                BEGIN
                    SET @updated_rows = COALESCE(@updated_rows, 0) + 1;
                    IF @updated_rows = 2 THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test second row'; END IF;
                END
                """);
        String query = "SELECT * FROM file_upload ORDER BY id";
        var before = db.queryForList(query);
        var failure = assertThrows(org.flywaydb.core.api.FlywayException.class, () -> flyway(url, false).migrate());
        assertTrue(failure.getMessage().contains("test second row"), failure::getMessage);
        assertEquals(before, db.queryForList(query));
        assertEquals(0, db.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version='4' AND success=1", Integer.class));
    }

    private String createV3Schema() throws Exception {
        String url = createSchema();
        Flyway.configure().dataSource(url, user, password).target("3").load().migrate();
        return url;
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

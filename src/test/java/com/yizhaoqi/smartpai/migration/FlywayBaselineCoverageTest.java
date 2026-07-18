package com.yizhaoqi.smartpai.migration;

import com.yizhaoqi.smartpai.SmartPaiApplication;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlywayBaselineCoverageTest {

    private static final String MIGRATION_RESOURCE = "db/migration/V1__baseline_schema.sql";
    private static final String IDEMPOTENCY_MIGRATION_RESOURCE =
            "db/migration/V2__store_inventory_ledger_idempotency.sql";
    private static final int EXPECTED_COLUMN_COUNT = 281;
    private static final int EXPECTED_TABLE_COMMENT_COUNT = 29;
    private static final int EXPECTED_COLUMN_COMMENT_COUNT = 281;
    private static final int EXPECTED_TOTAL_COMMENT_COUNT = 310;

    private static final Pattern CREATE_TABLE_PATTERN = Pattern.compile(
            "(?is)\\bCREATE\\s+TABLE\\s+`(?<table>[^`]+)`\\s*\\((?<body>.*?)\\)\\s*(?<options>ENGINE\\s*=\\s*InnoDB.*?)\\s*;"
    );
    private static final Pattern TABLE_COMMENT_PATTERN = Pattern.compile(
            "(?is)\\bCOMMENT\\s*=\\s*'(?<comment>(?:''|[^'])*)'"
    );
    private static final Pattern COLUMN_PATTERN = Pattern.compile(
            "(?is)^`(?<column>[^`]+)`\\s+(?<type>[A-Z]+(?:\\([^)]*\\))?)(?<attributes>.*)$"
    );
    private static final Pattern COLUMN_COMMENT_PATTERN = Pattern.compile(
            "(?is)\\s+COMMENT\\s+'(?<comment>(?:''|[^'])*)'\\s*$"
    );
    private static final Pattern PRIMARY_KEY_PATTERN = Pattern.compile(
            "(?is)^PRIMARY\\s+KEY\\s*\\((?<columns>.*)\\)$"
    );
    private static final Pattern UNIQUE_KEY_PATTERN = Pattern.compile(
            "(?is)^UNIQUE\\s+KEY\\s+`(?<name>[^`]+)`\\s*\\((?<columns>.*)\\)$"
    );
    private static final Pattern INDEX_PATTERN = Pattern.compile(
            "(?is)^KEY\\s+`(?<name>[^`]+)`\\s*\\((?<columns>.*)\\)$"
    );
    private static final Pattern FOREIGN_KEY_PATTERN = Pattern.compile(
            "(?is)\\bALTER\\s+TABLE\\s+`(?<table>[^`]+)`\\s+"
                    + "ADD\\s+CONSTRAINT\\s+`(?<name>[^`]+)`\\s+"
                    + "FOREIGN\\s+KEY\\s*\\((?<columns>[^)]*)\\)\\s+"
                    + "REFERENCES\\s+`(?<referencedTable>[^`]+)`\\s*\\((?<referencedColumns>[^)]*)\\)\\s*;"
    );
    private static final Pattern DEFAULT_PATTERN = Pattern.compile(
            "(?is)\\bDEFAULT\\s+(?<value>'(?:''|[^'])*'|[^\\s]+)"
    );

    private static final List<String> EXPECTED_TABLES = List.of(
            "business_roles",
            "chunk_info",
            "conversation_sessions",
            "conversations",
            "document_vectors",
            "file_upload",
            "invite_codes",
            "model_provider_configs",
            "organization_tags",
            "permissions",
            "rate_limit_configs",
            "recharge_orders",
            "recharge_packages",
            "role_permissions",
            "store_inbound_item",
            "store_inbound_order",
            "store_inventory_ledger",
            "store_inventory_stock",
            "store_outbound_item",
            "store_outbound_order",
            "store_product",
            "store_sales_bill",
            "store_sales_bill_change_log",
            "store_sales_bill_item",
            "user_business_roles",
            "user_daily_chat_count",
            "user_permission_overrides",
            "user_token_record",
            "users"
    );

    private static final Set<ColumnContract> EXPECTED_COLUMNS = expectedColumns("""
            business_roles: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; code VARCHAR(80) NOT_NULL NO_DEFAULT; name VARCHAR(80) NOT_NULL NO_DEFAULT; active BIT NOT_NULL NO_DEFAULT; system_role BIT NOT_NULL NO_DEFAULT
            permissions: code VARCHAR(120) NOT_NULL NO_DEFAULT; system_code VARCHAR(40) NOT_NULL NO_DEFAULT; module_name VARCHAR(60) NOT_NULL NO_DEFAULT; operation VARCHAR(40) NOT_NULL NO_DEFAULT; description VARCHAR(200) NOT_NULL NO_DEFAULT
            users: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; username VARCHAR(255) NOT_NULL NO_DEFAULT; password VARCHAR(255) NOT_NULL NO_DEFAULT; role ENUM('ADMIN','USER') NOT_NULL NO_DEFAULT; org_tags VARCHAR(255) NULLABLE NO_DEFAULT; primary_org VARCHAR(255) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            chunk_info: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; file_md5 VARCHAR(32) NOT_NULL NO_DEFAULT; chunk_index INT NOT_NULL NO_DEFAULT; chunk_md5 VARCHAR(32) NOT_NULL NO_DEFAULT; storage_path VARCHAR(255) NOT_NULL NO_DEFAULT
            document_vectors: vector_id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; file_md5 VARCHAR(32) NOT_NULL NO_DEFAULT; chunk_id INT NOT_NULL NO_DEFAULT; text_content LONGTEXT NULLABLE NO_DEFAULT; page_number INT NULLABLE NO_DEFAULT; anchor_text VARCHAR(512) NULLABLE NO_DEFAULT; model_version VARCHAR(32) NULLABLE NO_DEFAULT; user_id VARCHAR(64) NOT_NULL NO_DEFAULT; org_tag VARCHAR(50) NULLABLE NO_DEFAULT; is_public BIT NOT_NULL NO_DEFAULT
            file_upload: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; file_md5 VARCHAR(32) NOT_NULL NO_DEFAULT; file_name VARCHAR(255) NULLABLE NO_DEFAULT; total_size BIGINT NOT_NULL NO_DEFAULT; status INT NOT_NULL NO_DEFAULT; user_id VARCHAR(64) NOT_NULL NO_DEFAULT; org_tag VARCHAR(255) NULLABLE NO_DEFAULT; is_public BIT NOT_NULL NO_DEFAULT; estimated_embedding_tokens BIGINT NULLABLE NO_DEFAULT; estimated_chunk_count INT NULLABLE NO_DEFAULT; actual_embedding_tokens BIGINT NULLABLE NO_DEFAULT; actual_chunk_count INT NULLABLE NO_DEFAULT; vectorization_status VARCHAR(32) NULLABLE NO_DEFAULT; vectorization_error_message VARCHAR(1000) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; merged_at DATETIME(6) NULLABLE NO_DEFAULT
            model_provider_configs: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; config_scope VARCHAR(32) NOT_NULL NO_DEFAULT; provider_code VARCHAR(64) NOT_NULL NO_DEFAULT; display_name VARCHAR(128) NOT_NULL NO_DEFAULT; api_style VARCHAR(64) NOT_NULL NO_DEFAULT; api_base_url VARCHAR(512) NOT_NULL NO_DEFAULT; model_name VARCHAR(255) NOT_NULL NO_DEFAULT; api_key_ciphertext VARCHAR(2048) NULLABLE NO_DEFAULT; embedding_dimension INT NULLABLE NO_DEFAULT; enabled BIT NOT_NULL NO_DEFAULT; active BIT NOT_NULL NO_DEFAULT; updated_by VARCHAR(255) NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            rate_limit_configs: config_key VARCHAR(64) NOT_NULL NO_DEFAULT; single_max INT NULLABLE NO_DEFAULT; single_window_seconds BIGINT NULLABLE NO_DEFAULT; minute_max BIGINT NULLABLE NO_DEFAULT; minute_window_seconds BIGINT NULLABLE NO_DEFAULT; day_max BIGINT NULLABLE NO_DEFAULT; day_window_seconds BIGINT NULLABLE NO_DEFAULT; updated_by VARCHAR(255) NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            recharge_packages: id INT NOT_NULL NO_DEFAULT AUTO_INCREMENT; package_name VARCHAR(128) NOT_NULL NO_DEFAULT; package_price BIGINT NOT_NULL NO_DEFAULT; package_desc TEXT NULLABLE NO_DEFAULT; package_benefit TEXT NULLABLE NO_DEFAULT; llm_token BIGINT NOT_NULL NO_DEFAULT; embedding_token BIGINT NOT_NULL NO_DEFAULT; enabled BIT NOT_NULL NO_DEFAULT; deleted BIT NOT_NULL NO_DEFAULT; sort_order INT NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_inbound_order: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; order_no VARCHAR(64) NOT_NULL NO_DEFAULT; inbound_type ENUM('INITIAL','OTHER','PROFIT','PURCHASE','RETURN') NOT_NULL NO_DEFAULT; status ENUM('CANCELLED','CONFIRMED','DRAFT') NOT_NULL NO_DEFAULT; supplier VARCHAR(128) NULLABLE NO_DEFAULT; remark VARCHAR(512) NULLABLE NO_DEFAULT; confirmed_by VARCHAR(64) NULLABLE NO_DEFAULT; confirmed_at DATETIME(6) NULLABLE NO_DEFAULT; cancelled_by VARCHAR(64) NULLABLE NO_DEFAULT; cancelled_at DATETIME(6) NULLABLE NO_DEFAULT; created_by VARCHAR(64) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_inventory_ledger: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; product_sku VARCHAR(64) NOT_NULL NO_DEFAULT; warehouse_code VARCHAR(64) NOT_NULL NO_DEFAULT; change_type ENUM('ADJUST','CANCEL','INBOUND','OUTBOUND','REVERSE') NOT_NULL NO_DEFAULT; business_order_no VARCHAR(64) NOT_NULL NO_DEFAULT; quantity_before INT NOT_NULL NO_DEFAULT; change_quantity INT NOT_NULL NO_DEFAULT; quantity_after INT NOT_NULL NO_DEFAULT; operator VARCHAR(64) NULLABLE NO_DEFAULT; operated_at DATETIME(6) NOT_NULL NO_DEFAULT; operation_source ENUM('IMPORT','INBOUND_ORDER','OUTBOUND_ORDER','SALES_BILL','SYSTEM') NOT_NULL NO_DEFAULT; remark VARCHAR(512) NULLABLE NO_DEFAULT
            store_inventory_stock: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; product_sku VARCHAR(64) NOT_NULL NO_DEFAULT; warehouse_code VARCHAR(64) NOT_NULL NO_DEFAULT; current_quantity INT NOT_NULL NO_DEFAULT; available_quantity INT NOT_NULL NO_DEFAULT; safe_stock INT NOT_NULL NO_DEFAULT; last_inbound_at DATETIME(6) NULLABLE NO_DEFAULT; last_outbound_at DATETIME(6) NULLABLE NO_DEFAULT; status ENUM('DISABLED','LOW_STOCK','NORMAL','OUT_OF_STOCK') NOT_NULL NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_outbound_order: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; order_no VARCHAR(64) NOT_NULL NO_DEFAULT; outbound_type ENUM('DEFICIT','INTERNAL','LOSS','OTHER','RETURN','SALE') NOT_NULL NO_DEFAULT; status ENUM('CANCELLED','CONFIRMED','DRAFT') NOT_NULL NO_DEFAULT; related_bill_no VARCHAR(64) NULLABLE NO_DEFAULT; remark VARCHAR(512) NULLABLE NO_DEFAULT; confirmed_by VARCHAR(64) NULLABLE NO_DEFAULT; confirmed_at DATETIME(6) NULLABLE NO_DEFAULT; cancelled_by VARCHAR(64) NULLABLE NO_DEFAULT; cancelled_at DATETIME(6) NULLABLE NO_DEFAULT; created_by VARCHAR(64) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_product: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; sku VARCHAR(64) NOT_NULL NO_DEFAULT; name VARCHAR(128) NOT_NULL NO_DEFAULT; category ENUM('ACCESSORY','CARE_SOLUTION','CONTACT_LENS','FRAME','LENS','OTHER','SUNGLASSES') NOT_NULL NO_DEFAULT; brand VARCHAR(128) NULLABLE NO_DEFAULT; model VARCHAR(128) NULLABLE NO_DEFAULT; barcode VARCHAR(128) NULLABLE NO_DEFAULT; specification VARCHAR(512) NULLABLE NO_DEFAULT; color VARCHAR(64) NULLABLE NO_DEFAULT; material VARCHAR(128) NULLABLE NO_DEFAULT; unit ENUM('BOTTLE','BOX','ITEM','PAIR','PIECE') NOT_NULL NO_DEFAULT; purchase_price DECIMAL(12,2) NULLABLE NO_DEFAULT; retail_price DECIMAL(12,2) NULLABLE NO_DEFAULT; supplier VARCHAR(128) NULLABLE NO_DEFAULT; safe_stock INT NOT_NULL NO_DEFAULT; status ENUM('DELISTED','DISABLED','ENABLED','OUT_OF_STOCK') NOT_NULL NO_DEFAULT; created_by VARCHAR(64) NULLABLE NO_DEFAULT; updated_by VARCHAR(64) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_sales_bill: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; bill_no VARCHAR(64) NOT_NULL NO_DEFAULT; customer_name VARCHAR(64) NOT_NULL NO_DEFAULT; customer_phone VARCHAR(32) NOT_NULL NO_DEFAULT; purchase_date DATE NOT_NULL NO_DEFAULT; left_myopia_degree DECIMAL(6,2) NULLABLE NO_DEFAULT; left_astigmatism DECIMAL(6,2) NULLABLE NO_DEFAULT; left_axis INT NULLABLE NO_DEFAULT; right_myopia_degree DECIMAL(6,2) NULLABLE NO_DEFAULT; right_astigmatism DECIMAL(6,2) NULLABLE NO_DEFAULT; right_axis INT NULLABLE NO_DEFAULT; pupillary_distance DECIMAL(6,2) NULLABLE NO_DEFAULT; frame_model VARCHAR(128) NULLABLE NO_DEFAULT; lens_model VARCHAR(128) NULLABLE NO_DEFAULT; payment_amount DECIMAL(12,2) NULLABLE NO_DEFAULT; discount_amount DECIMAL(12,2) NULLABLE NO_DEFAULT; actual_amount DECIMAL(12,2) NULLABLE NO_DEFAULT; payment_method ENUM('ALIPAY','BANK_CARD','CASH','OTHER','WECHAT') NULLABLE NO_DEFAULT; salesperson VARCHAR(64) NULLABLE NO_DEFAULT; optometrist VARCHAR(64) NULLABLE NO_DEFAULT; remark VARCHAR(512) NULLABLE NO_DEFAULT; created_by VARCHAR(64) NULLABLE NO_DEFAULT; updated_by VARCHAR(64) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_sales_bill_change_log: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; bill_id BIGINT NOT_NULL NO_DEFAULT; bill_no VARCHAR(64) NOT_NULL NO_DEFAULT; before_snapshot VARCHAR(1024) NOT_NULL NO_DEFAULT; after_snapshot VARCHAR(1024) NOT_NULL NO_DEFAULT; changed_by VARCHAR(64) NULLABLE NO_DEFAULT; changed_at DATETIME(6) NULLABLE NO_DEFAULT
            user_daily_chat_count: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; user_id VARCHAR(50) NOT_NULL NO_DEFAULT; record_date DATE NOT_NULL NO_DEFAULT; chat_request_count BIGINT NOT_NULL NO_DEFAULT; created_at DATETIME(6) NOT_NULL NO_DEFAULT; updated_at DATETIME(6) NOT_NULL NO_DEFAULT
            user_token_record: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; user_id VARCHAR(255) NOT_NULL NO_DEFAULT; record_date DATE NOT_NULL NO_DEFAULT; token_type ENUM('EMBEDDING','LLM') NOT_NULL NO_DEFAULT; change_type ENUM('CONSUME','INCREASE') NOT_NULL NO_DEFAULT; amount BIGINT NOT_NULL NO_DEFAULT; balance_before BIGINT NULLABLE NO_DEFAULT; balance_after BIGINT NULLABLE NO_DEFAULT; reason VARCHAR(500) NULLABLE NO_DEFAULT; remark VARCHAR(500) NULLABLE NO_DEFAULT; request_count BIGINT NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT
            role_permissions: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; role_id BIGINT NOT_NULL NO_DEFAULT; permission_code VARCHAR(120) NOT_NULL NO_DEFAULT
            user_business_roles: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; user_id BIGINT NOT_NULL NO_DEFAULT; role_id BIGINT NOT_NULL NO_DEFAULT
            user_permission_overrides: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; user_id BIGINT NOT_NULL NO_DEFAULT; permission_code VARCHAR(120) NOT_NULL NO_DEFAULT; effect ENUM('DENY','GRANT') NOT_NULL NO_DEFAULT
            conversation_sessions: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; user_id BIGINT NOT_NULL NO_DEFAULT; conversation_id VARCHAR(64) NOT_NULL NO_DEFAULT; title VARCHAR(255) NULLABLE NO_DEFAULT; status ENUM('ACTIVE','ARCHIVED') NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            conversations: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; user_id BIGINT NOT_NULL NO_DEFAULT; question TEXT NOT_NULL NO_DEFAULT; answer TEXT NOT_NULL NO_DEFAULT; conversation_id VARCHAR(64) NULLABLE NO_DEFAULT; reference_mappings_json LONGTEXT NULLABLE NO_DEFAULT; timestamp DATETIME(6) NULLABLE NO_DEFAULT
            invite_codes: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; code VARCHAR(64) NOT_NULL NO_DEFAULT; max_uses INT NOT_NULL NO_DEFAULT; used_count INT NOT_NULL NO_DEFAULT; expires_at DATETIME(6) NULLABLE NO_DEFAULT; enabled BIT NOT_NULL NO_DEFAULT; created_by BIGINT NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            organization_tags: tag_id VARCHAR(255) NOT_NULL NO_DEFAULT; name VARCHAR(255) NOT_NULL NO_DEFAULT; description TEXT NULLABLE NO_DEFAULT; parent_tag VARCHAR(255) NULLABLE NO_DEFAULT; upload_max_size_bytes BIGINT NULLABLE NO_DEFAULT; created_by BIGINT NOT_NULL NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            recharge_orders: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; trade_no VARCHAR(255) NOT_NULL NO_DEFAULT; user_id VARCHAR(64) NOT_NULL NO_DEFAULT; package_id INT NOT_NULL NO_DEFAULT; amount BIGINT NOT_NULL NO_DEFAULT; llm_token BIGINT NOT_NULL NO_DEFAULT; embedding_token BIGINT NOT_NULL NO_DEFAULT; wx_transaction_id VARCHAR(255) NULLABLE NO_DEFAULT; status ENUM('CANCELLED','FAIL','NOT_PAY','PAYING','SUCCEED') NOT_NULL NO_DEFAULT; description VARCHAR(255) NULLABLE NO_DEFAULT; pay_time DATETIME(6) NULLABLE NO_DEFAULT; created_at DATETIME(6) NULLABLE NO_DEFAULT; updated_at DATETIME(6) NULLABLE NO_DEFAULT
            store_inbound_item: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; order_id BIGINT NULLABLE NO_DEFAULT; product_sku VARCHAR(64) NOT_NULL NO_DEFAULT; product_name_snapshot VARCHAR(128) NOT_NULL NO_DEFAULT; quantity INT NOT_NULL NO_DEFAULT; unit_price DECIMAL(12,2) NULLABLE NO_DEFAULT; total_amount DECIMAL(12,2) NULLABLE NO_DEFAULT; batch_no VARCHAR(128) NULLABLE NO_DEFAULT; production_date DATE NULLABLE NO_DEFAULT; expiration_date DATE NULLABLE NO_DEFAULT
            store_outbound_item: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; order_id BIGINT NULLABLE NO_DEFAULT; product_sku VARCHAR(64) NOT_NULL NO_DEFAULT; product_name_snapshot VARCHAR(128) NOT_NULL NO_DEFAULT; quantity INT NOT_NULL NO_DEFAULT; unit_price DECIMAL(12,2) NULLABLE NO_DEFAULT; total_amount DECIMAL(12,2) NULLABLE NO_DEFAULT
            store_sales_bill_item: id BIGINT NOT_NULL NO_DEFAULT AUTO_INCREMENT; bill_id BIGINT NULLABLE NO_DEFAULT; product_sku VARCHAR(64) NOT_NULL NO_DEFAULT; product_name_snapshot VARCHAR(128) NOT_NULL NO_DEFAULT; quantity INT NOT_NULL NO_DEFAULT; unit_price DECIMAL(12,2) NULLABLE NO_DEFAULT; total_amount DECIMAL(12,2) NULLABLE NO_DEFAULT
            """);

    private static final Set<String> EXPECTED_PRIMARY_KEYS = expectedSet("""
            business_roles|PRIMARY|id
            permissions|PRIMARY|code
            users|PRIMARY|id
            chunk_info|PRIMARY|id
            document_vectors|PRIMARY|vector_id
            file_upload|PRIMARY|id
            model_provider_configs|PRIMARY|id
            rate_limit_configs|PRIMARY|config_key
            recharge_packages|PRIMARY|id
            store_inbound_order|PRIMARY|id
            store_inventory_ledger|PRIMARY|id
            store_inventory_stock|PRIMARY|id
            store_outbound_order|PRIMARY|id
            store_product|PRIMARY|id
            store_sales_bill|PRIMARY|id
            store_sales_bill_change_log|PRIMARY|id
            user_daily_chat_count|PRIMARY|id
            user_token_record|PRIMARY|id
            role_permissions|PRIMARY|id
            user_business_roles|PRIMARY|id
            user_permission_overrides|PRIMARY|id
            conversation_sessions|PRIMARY|id
            conversations|PRIMARY|id
            invite_codes|PRIMARY|id
            organization_tags|PRIMARY|tag_id
            recharge_orders|PRIMARY|id
            store_inbound_item|PRIMARY|id
            store_outbound_item|PRIMARY|id
            store_sales_bill_item|PRIMARY|id
            """);

    private static final Set<String> EXPECTED_UNIQUE_KEYS = expectedSet("""
            business_roles|uk_business_roles_code|code
            users|uk_users_username|username
            chunk_info|uk_file_md5_chunk_index|file_md5,chunk_index
            file_upload|uk_file_upload_md5_user|file_md5,user_id
            model_provider_configs|idx_model_provider_scope_provider|config_scope,provider_code
            store_inbound_order|uk_store_inbound_order_no|order_no
            store_inventory_stock|uk_store_inventory_stock_sku_warehouse|product_sku,warehouse_code
            store_outbound_order|uk_store_outbound_order_no|order_no
            store_product|uk_store_product_sku|sku
            store_sales_bill|uk_store_sales_bill_no|bill_no
            user_daily_chat_count|uk_user_date|user_id,record_date
            role_permissions|uk_role_permissions_role_permission|role_id,permission_code
            user_business_roles|uk_user_business_roles_user_role|user_id,role_id
            user_permission_overrides|uk_user_permission_overrides_user_permission|user_id,permission_code
            conversation_sessions|idx_cs_conversation_id|conversation_id
            invite_codes|idx_invite_code_code|code
            recharge_orders|uk_recharge_orders_trade_no|trade_no
            """);

    private static final Set<String> EXPECTED_INDEXES = expectedSet("""
            model_provider_configs|idx_model_provider_scope|config_scope
            store_inventory_ledger|idx_store_inventory_ledger_sku|product_sku
            store_inventory_ledger|idx_store_inventory_ledger_order_no|business_order_no
            store_inventory_stock|idx_store_inventory_stock_sku|product_sku
            store_inventory_stock|idx_store_inventory_stock_status|status
            store_product|idx_store_product_category|category
            store_product|idx_store_product_status|status
            store_sales_bill|idx_store_sales_bill_no|bill_no
            store_sales_bill|idx_store_sales_bill_phone|customer_phone
            store_sales_bill|idx_store_sales_bill_purchase_date|purchase_date
            user_daily_chat_count|idx_record_date|record_date
            user_token_record|idx_user_date|user_id,record_date
            conversation_sessions|idx_cs_user_id|user_id
            conversation_sessions|idx_cs_status|status
            conversations|idx_user_id|user_id
            conversations|idx_timestamp|timestamp
            conversations|idx_conversation_id|conversation_id
            invite_codes|idx_invite_code_enabled|enabled
            """);

    private static final Set<String> EXPECTED_FOREIGN_KEYS = expectedSet("""
            conversation_sessions|fk_conversation_sessions_user|user_id|users|id
            conversations|fk_conversations_user|user_id|users|id
            invite_codes|fk_invite_codes_created_by|created_by|users|id
            organization_tags|fk_organization_tags_created_by|created_by|users|id
            store_inbound_item|fk_store_inbound_item_order|order_id|store_inbound_order|id
            store_outbound_item|fk_store_outbound_item_order|order_id|store_outbound_order|id
            store_sales_bill_item|fk_store_sales_bill_item_bill|bill_id|store_sales_bill|id
            """);

    @Test
    void productionEntitySetMustMatchTheBaselineAndExcludeTestFixtures()
            throws IOException, URISyntaxException, ClassNotFoundException {
        Set<String> entityTables = new TreeSet<>();
        var mainClasses = java.nio.file.Path.of(
                SmartPaiApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI()
        );
        var applicationClasses = mainClasses.resolve("com/yizhaoqi/smartpai");

        try (var classFiles = Files.walk(applicationClasses)) {
            for (var classFile : classFiles.filter(path -> path.toString().endsWith(".class")).toList()) {
                String className = mainClasses.relativize(classFile).toString()
                        .replace(java.io.File.separatorChar, '.')
                        .replaceAll("\\.class$", "");
                Class<?> type = Class.forName(className, false, Thread.currentThread().getContextClassLoader());
                if (type.isAnnotationPresent(Entity.class)) {
                    Table table = type.getAnnotation(Table.class);
                    entityTables.add(table == null || table.name().isBlank()
                            ? camelCaseToSnakeCase(type.getSimpleName())
                            : table.name());
                }
            }
        }

        assertEquals(new TreeSet<>(EXPECTED_TABLES), entityTables,
                "生产运行时只能管理 V1 覆盖的 29 张实体表，测试夹具不得进入主 classpath");
        assertFalse(entityTables.contains("test_entity"), "test_entity 只能存在于测试作用域");
    }

    @Test
    void baselineMustDefineEveryCurrentEntityTableExactlyOnceWithComments() throws IOException {
        assertSchemaContract(readMigration());
    }

    @Test
    void idempotencyMigrationMustAddNullableSourceItemBeforeUniqueIndex() throws IOException {
        String migration = readMigration(IDEMPOTENCY_MIGRATION_RESOURCE, "Flyway V2 库存流水幂等迁移");
        assertIdempotencyMigrationContract(migration);
    }

    @Test
    void idempotencyMigrationContractMustRejectDdlHiddenInComments() throws IOException {
        String migration = readMigration(IDEMPOTENCY_MIGRATION_RESOURCE, "Flyway V2 库存流水幂等迁移");

        assertThrows(AssertionError.class, () -> assertIdempotencyMigrationContract("/*\n" + migration + "\n*/"));
    }

    @Test
    void idempotencyMigrationContractMustRejectUnexpectedThirdStatement() throws IOException {
        String migration = readMigration(IDEMPOTENCY_MIGRATION_RESOURCE, "Flyway V2 库存流水幂等迁移");

        assertThrows(AssertionError.class, () -> assertIdempotencyMigrationContract(
                migration + "\nDROP TABLE `store_inventory_ledger`;"));
    }

    private void assertIdempotencyMigrationContract(String migration) {
        String addColumn = """
                ALTER TABLE `store_inventory_ledger`
                    ADD COLUMN `source_item_id` BIGINT NULL COMMENT '触发本条流水的入库或出库明细主键；导入、调整等无明细来源时可为空';
                """.trim();
        String addUniqueIndex = """
                ALTER TABLE `store_inventory_ledger`
                    ADD UNIQUE INDEX `uk_store_inventory_ledger_operation_source_item`
                        (`operation_source`, `source_item_id`);
                """.trim();

        assertEquals(
                List.of(normalizeSqlStatement(addColumn), normalizeSqlStatement(addUniqueIndex)),
                executableSqlStatements(migration),
                "V2 去除注释后必须严格且依次只包含增加 source_item_id 和增加幂等唯一索引两条语句"
        );
    }

    private List<String> executableSqlStatements(String migration) {
        String executableSql = migration
                .replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("(?m)--[^\\r\\n]*$", " ")
                .replaceAll("(?m)#[^\\r\\n]*$", " ");
        List<String> statements = new ArrayList<>();
        for (String statement : executableSql.split(";")) {
            if (!statement.isBlank()) {
                statements.add(normalizeSqlStatement(statement));
            }
        }
        return List.copyOf(statements);
    }

    private String normalizeSqlStatement(String statement) {
        return statement.replaceFirst(";\\s*$", "").trim().replaceAll("\\s+", " ");
    }

    @Test
    void schemaContractMustRejectAnyColumnWithoutAComment() throws IOException {
        String migration = readMigration();
        String brokenMigration = replaceExactOnce(
                migration,
                "`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '业务角色自增主键，仅用于系统内部关联'",
                "`id` BIGINT NOT NULL AUTO_INCREMENT"
        );

        assertThrows(AssertionError.class, () -> assertSchemaContract(brokenMigration));
    }

    @Test
    void schemaContractMustRejectBrokenUniqueConstraints() throws IOException {
        String migration = readMigration();
        String brokenMigration = replaceExactOnce(
                migration,
                "UNIQUE KEY `uk_business_roles_code` (`code`)",
                "KEY `uk_business_roles_code` (`code`)"
        );

        assertThrows(AssertionError.class, () -> assertSchemaContract(brokenMigration));
    }

    @Test
    void schemaContractMustRejectBrokenOrdinaryIndexes() throws IOException {
        String migration = readMigration();
        String brokenMigration = replaceExactOnce(
                migration,
                "KEY `idx_model_provider_scope` (`config_scope`)",
                "KEY `idx_model_provider_scope_broken` (`config_scope`)"
        );

        assertThrows(AssertionError.class, () -> assertSchemaContract(brokenMigration));
    }

    @Test
    void schemaContractMustRejectBrokenForeignKeys() throws IOException {
        String migration = readMigration();
        String brokenMigration = replaceExactOnce(
                migration,
                "ADD CONSTRAINT `fk_conversation_sessions_user` FOREIGN KEY (`user_id`) REFERENCES `users` (`id`);",
                "ADD CONSTRAINT `fk_conversation_sessions_user` FOREIGN KEY (`user_id`) REFERENCES `business_roles` (`id`);"
        );

        assertThrows(AssertionError.class, () -> assertSchemaContract(brokenMigration));
    }

    private void assertSchemaContract(String migration) {
        String normalized = migration.toLowerCase(Locale.ROOT);

        assertFalse(normalized.contains("drop table"), "V1 基线禁止删除任何表");
        assertFalse(normalized.contains("ddl.sql"), "Flyway V1 必须自包含，不能引用旧 docs/databases/ddl.sql");

        ParsedSchema schema = parseSchema(migration);
        assertEquals(new TreeSet<>(EXPECTED_TABLES), schema.tables(), "V1 表集合必须与当前生产实体完全一致");
        assertFalse(schema.tables().contains("test_entity"), "V1 禁止创建仅供测试使用的 test_entity");
        assertEquals(EXPECTED_TABLES.size(), schema.createTableCount(), "V1 必须且只能创建当前 29 张实体表");

        assertEquals(EXPECTED_COLUMN_COUNT, schema.columnDefinitionCount(), "V1 列定义总数必须保持为 281");
        assertEquals(EXPECTED_TABLE_COMMENT_COUNT, schema.tableCommentCount(), "29 张业务表必须全部包含非空表注释");
        assertEquals(EXPECTED_COLUMN_COMMENT_COUNT, schema.columnCommentCount(), "281 个业务列必须全部包含非空列注释");
        assertEquals(EXPECTED_TOTAL_COMMENT_COUNT, schema.totalCommentCount(), "V1 必须恰好包含 29 条表注释和 281 条列注释");
        assertTrue(schema.missingTableComments().isEmpty(),
                () -> "缺少非空表注释: " + schema.missingTableComments());
        assertTrue(schema.missingColumnComments().isEmpty(),
                () -> "缺少非空列注释: " + schema.missingColumnComments());

        assertEquals(EXPECTED_COLUMNS, schema.columns(), "列名、类型、长度、可空性、默认值或自增属性发生变化");
        assertEquals(EXPECTED_PRIMARY_KEYS.size(), schema.primaryKeyCount(), "主键定义数量必须保持不变");
        assertEquals(EXPECTED_PRIMARY_KEYS, schema.primaryKeys(), "主键定义发生变化");
        assertEquals(EXPECTED_UNIQUE_KEYS.size(), schema.uniqueKeyCount(), "唯一约束数量必须保持不变");
        assertEquals(EXPECTED_UNIQUE_KEYS, schema.uniqueKeys(), "唯一约束名称或列集合发生变化");
        assertEquals(EXPECTED_INDEXES.size(), schema.indexCount(), "普通索引数量必须保持不变");
        assertEquals(EXPECTED_INDEXES, schema.indexes(), "普通索引名称或列集合发生变化");
        assertEquals(EXPECTED_FOREIGN_KEYS.size(), schema.foreignKeyCount(), "外键数量必须保持不变");
        assertEquals(EXPECTED_FOREIGN_KEYS, schema.foreignKeys(), "外键名称、关联列或目标表发生变化");
    }

    private ParsedSchema parseSchema(String migration) {
        Set<String> tables = new TreeSet<>();
        Set<ColumnContract> columns = new LinkedHashSet<>();
        Set<String> missingTableComments = new TreeSet<>();
        Set<String> missingColumnComments = new TreeSet<>();
        Set<String> primaryKeys = new TreeSet<>();
        Set<String> uniqueKeys = new TreeSet<>();
        Set<String> indexes = new TreeSet<>();
        Set<String> foreignKeys = new TreeSet<>();
        int createTableCount = 0;
        int columnDefinitionCount = 0;
        int tableCommentCount = 0;
        int columnCommentCount = 0;
        int primaryKeyCount = 0;
        int uniqueKeyCount = 0;
        int indexCount = 0;

        Matcher tableMatcher = CREATE_TABLE_PATTERN.matcher(migration);
        while (tableMatcher.find()) {
            createTableCount++;
            String table = tableMatcher.group("table");
            assertTrue(tables.add(table), () -> "重复 CREATE TABLE: " + table);

            Matcher tableCommentMatcher = TABLE_COMMENT_PATTERN.matcher(tableMatcher.group("options"));
            if (tableCommentMatcher.find() && !tableCommentMatcher.group("comment").isBlank()) {
                tableCommentCount++;
            } else {
                missingTableComments.add(table);
            }

            for (String definition : splitTopLevelDefinitions(tableMatcher.group("body"))) {
                String trimmed = definition.trim();
                if (trimmed.startsWith("`")) {
                    columnDefinitionCount++;
                    ColumnParseResult parsedColumn = parseColumn(table, trimmed);
                    assertTrue(columns.add(parsedColumn.contract()),
                            () -> "重复列定义: " + table + "." + parsedColumn.contract().column());
                    if (parsedColumn.hasComment()) {
                        columnCommentCount++;
                    } else {
                        missingColumnComments.add(table + "." + parsedColumn.contract().column());
                    }
                    continue;
                }

                Matcher primaryKeyMatcher = PRIMARY_KEY_PATTERN.matcher(trimmed);
                Matcher uniqueKeyMatcher = UNIQUE_KEY_PATTERN.matcher(trimmed);
                Matcher indexMatcher = INDEX_PATTERN.matcher(trimmed);
                if (primaryKeyMatcher.matches()) {
                    primaryKeyCount++;
                    primaryKeys.add(table + "|PRIMARY|" + normalizeColumns(primaryKeyMatcher.group("columns")));
                } else if (uniqueKeyMatcher.matches()) {
                    uniqueKeyCount++;
                    uniqueKeys.add(table + "|" + uniqueKeyMatcher.group("name") + "|"
                            + normalizeColumns(uniqueKeyMatcher.group("columns")));
                } else if (indexMatcher.matches()) {
                    indexCount++;
                    indexes.add(table + "|" + indexMatcher.group("name") + "|"
                            + normalizeColumns(indexMatcher.group("columns")));
                } else {
                    throw new AssertionError("无法识别的表级定义，禁止将索引或约束误判为列: " + table + " -> " + trimmed);
                }
            }
        }

        Matcher foreignKeyMatcher = FOREIGN_KEY_PATTERN.matcher(migration);
        int foreignKeyCount = 0;
        while (foreignKeyMatcher.find()) {
            foreignKeyCount++;
            foreignKeys.add(foreignKeyMatcher.group("table") + "|" + foreignKeyMatcher.group("name") + "|"
                    + normalizeColumns(foreignKeyMatcher.group("columns")) + "|"
                    + foreignKeyMatcher.group("referencedTable") + "|"
                    + normalizeColumns(foreignKeyMatcher.group("referencedColumns")));
        }

        return new ParsedSchema(
                tables,
                columns,
                missingTableComments,
                missingColumnComments,
                primaryKeys,
                uniqueKeys,
                indexes,
                foreignKeys,
                createTableCount,
                columnDefinitionCount,
                tableCommentCount,
                columnCommentCount,
                Math.toIntExact(countMatches(Pattern.compile("(?i)\\bCOMMENT\\b"), migration)),
                primaryKeyCount,
                uniqueKeyCount,
                indexCount,
                foreignKeyCount
        );
    }

    private ColumnParseResult parseColumn(String table, String definition) {
        Matcher columnMatcher = COLUMN_PATTERN.matcher(definition);
        assertTrue(columnMatcher.matches(), () -> "无法解析列定义: " + table + " -> " + definition);

        String column = columnMatcher.group("column");
        String type = normalizeSqlFragment(columnMatcher.group("type"));
        String attributes = columnMatcher.group("attributes").trim();

        Matcher commentMatcher = COLUMN_COMMENT_PATTERN.matcher(attributes);
        boolean hasCommentClause = commentMatcher.find();
        boolean hasComment = hasCommentClause && !commentMatcher.group("comment").isBlank();
        if (hasCommentClause) {
            attributes = attributes.substring(0, commentMatcher.start()).trim();
        }

        String nullability;
        if (containsSqlToken(attributes, "NOT NULL")) {
            nullability = "NOT_NULL";
            attributes = removeSqlToken(attributes, "NOT NULL");
        } else if (containsSqlToken(attributes, "NULL")) {
            nullability = "NULLABLE";
            attributes = removeSqlToken(attributes, "NULL");
        } else {
            nullability = "IMPLICIT_NULL";
        }

        boolean autoIncrement = containsSqlToken(attributes, "AUTO_INCREMENT");
        if (autoIncrement) {
            attributes = removeSqlToken(attributes, "AUTO_INCREMENT");
        }

        Matcher defaultMatcher = DEFAULT_PATTERN.matcher(attributes);
        String defaultValue = "NO_DEFAULT";
        if (defaultMatcher.find()) {
            defaultValue = "DEFAULT=" + normalizeSqlFragment(defaultMatcher.group("value"));
            attributes = (attributes.substring(0, defaultMatcher.start())
                    + " " + attributes.substring(defaultMatcher.end())).trim();
        }

        ColumnContract contract = new ColumnContract(
                table,
                column,
                type,
                nullability,
                defaultValue,
                autoIncrement,
                normalizeSqlFragment(attributes)
        );
        return new ColumnParseResult(contract, hasComment);
    }

    private List<String> splitTopLevelDefinitions(String tableBody) {
        List<String> definitions = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int parenthesisDepth = 0;
        boolean inSingleQuote = false;
        boolean inBacktick = false;

        for (int index = 0; index < tableBody.length(); index++) {
            char currentCharacter = tableBody.charAt(index);
            char nextCharacter = index + 1 < tableBody.length() ? tableBody.charAt(index + 1) : '\0';

            if (currentCharacter == '\'' && !inBacktick) {
                current.append(currentCharacter);
                if (inSingleQuote && nextCharacter == '\'') {
                    current.append(nextCharacter);
                    index++;
                } else {
                    inSingleQuote = !inSingleQuote;
                }
                continue;
            }
            if (currentCharacter == '`' && !inSingleQuote) {
                inBacktick = !inBacktick;
            } else if (!inSingleQuote && !inBacktick) {
                if (currentCharacter == '(') {
                    parenthesisDepth++;
                } else if (currentCharacter == ')') {
                    parenthesisDepth--;
                } else if (currentCharacter == ',' && parenthesisDepth == 0) {
                    definitions.add(current.toString());
                    current.setLength(0);
                    continue;
                }
            }
            current.append(currentCharacter);
        }

        if (!current.toString().isBlank()) {
            definitions.add(current.toString());
        }
        assertEquals(0, parenthesisDepth, "CREATE TABLE 内部括号必须成对");
        assertFalse(inSingleQuote, "CREATE TABLE 内部字符串引号必须成对");
        assertFalse(inBacktick, "CREATE TABLE 内部标识符引号必须成对");
        return definitions;
    }

    private String normalizeColumns(String columnList) {
        Matcher matcher = Pattern.compile("`([^`]+)`").matcher(columnList);
        List<String> columns = new ArrayList<>();
        while (matcher.find()) {
            columns.add(matcher.group(1));
        }
        assertFalse(columns.isEmpty(), () -> "索引或约束未包含反引号列名: " + columnList);
        return String.join(",", columns);
    }

    private boolean containsSqlToken(String input, String token) {
        return Pattern.compile("(?i)(?:^|\\s)" + Pattern.quote(token) + "(?:$|\\s)").matcher(input).find();
    }

    private String removeSqlToken(String input, String token) {
        return input.replaceFirst("(?i)(?:^|\\s)" + Pattern.quote(token) + "(?=$|\\s)", " ").trim();
    }

    private String normalizeSqlFragment(String value) {
        return value.trim().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
    }

    private String replaceExactOnce(String input, String target, String replacement) {
        assertTrue(input.contains(target), () -> "mutation 目标不存在: " + target);
        String mutated = input.replaceFirst(Pattern.quote(target), Matcher.quoteReplacement(replacement));
        assertFalse(mutated.contains(target), () -> "mutation 未生效: " + target);
        return mutated;
    }

    private String readMigration() throws IOException {
        String migration = readMigration(MIGRATION_RESOURCE, "Flyway V1 基线资源");
        assertTrue(migration.contains("CREATE TABLE"), "Flyway V1 必须包含建表语句");
        return migration;
    }

    private String readMigration(String resource, String description) throws IOException {
        InputStream input = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(resource);
        assertNotNull(input, () -> "缺少" + description + ": " + resource);
        try (input) {
            String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            return sql;
        }
    }

    private long countMatches(Pattern pattern, String input) {
        Matcher matcher = pattern.matcher(input);
        long count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private static Set<ColumnContract> expectedColumns(String snapshot) {
        Set<ColumnContract> columns = new LinkedHashSet<>();
        for (String line : snapshot.lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            int separator = line.indexOf(':');
            if (separator < 1) {
                throw new IllegalArgumentException("列契约快照缺少表名分隔符: " + line);
            }
            String table = line.substring(0, separator).trim();
            for (String columnSnapshot : line.substring(separator + 1).split(";")) {
                String[] parts = columnSnapshot.trim().split("\\s+");
                if (parts.length < 4 || parts.length > 5
                        || parts.length == 5 && !"AUTO_INCREMENT".equals(parts[4])) {
                    throw new IllegalArgumentException("无法解析列契约快照: " + columnSnapshot);
                }
                ColumnContract contract = new ColumnContract(
                        table,
                        parts[0],
                        parts[1],
                        parts[2],
                        parts[3],
                        parts.length == 5,
                        ""
                );
                if (!columns.add(contract)) {
                    throw new IllegalArgumentException("列契约快照包含重复项: " + contract);
                }
            }
        }
        return Set.copyOf(columns);
    }

    private static Set<String> expectedSet(String snapshot) {
        Set<String> values = new TreeSet<>();
        snapshot.lines()
                .map(String::trim)
                .filter(line -> !line.isBlank())
                .forEach(line -> {
                    if (!values.add(line)) {
                        throw new IllegalArgumentException("结构契约快照包含重复项: " + line);
                    }
                });
        return Set.copyOf(values);
    }

    private String camelCaseToSnakeCase(String value) {
        return value.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    private record ColumnContract(
            String table,
            String column,
            String type,
            String nullability,
            String defaultValue,
            boolean autoIncrement,
            String extraAttributes
    ) {
    }

    private record ColumnParseResult(ColumnContract contract, boolean hasComment) {
    }

    private record ParsedSchema(
            Set<String> tables,
            Set<ColumnContract> columns,
            Set<String> missingTableComments,
            Set<String> missingColumnComments,
            Set<String> primaryKeys,
            Set<String> uniqueKeys,
            Set<String> indexes,
            Set<String> foreignKeys,
            int createTableCount,
            int columnDefinitionCount,
            int tableCommentCount,
            int columnCommentCount,
            int totalCommentCount,
            int primaryKeyCount,
            int uniqueKeyCount,
            int indexCount,
            int foreignKeyCount
    ) {
    }
}

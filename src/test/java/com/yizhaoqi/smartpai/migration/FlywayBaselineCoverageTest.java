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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlywayBaselineCoverageTest {

    private static final String MIGRATION_RESOURCE = "db/migration/V1__baseline_schema.sql";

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
        String migration = readMigration();
        String normalized = migration.toLowerCase(Locale.ROOT);

        assertFalse(normalized.contains("drop table"), "V1 基线禁止删除任何表");
        assertFalse(normalized.contains("ddl.sql"), "Flyway V1 必须自包含，不能引用旧 docs/databases/ddl.sql");
        assertEquals(EXPECTED_TABLES.size(), countMatches(
                Pattern.compile("(?i)\\bcreate\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?`?[a-z0-9_]+`?"),
                migration
        ), "V1 只能创建当前 29 张实体表");

        for (String table : EXPECTED_TABLES) {
            Pattern createTable = Pattern.compile(
                    "(?is)\\bcreate\\s+table\\s+(?:if\\s+not\\s+exists\\s+)?`?"
                            + Pattern.quote(table)
                            + "`?\\s*\\(.*?\\)\\s*engine\\s*=.*?comment\\s*=\\s*'[^']+'\\s*;"
            );
            assertEquals(1, countMatches(createTable, migration),
                    () -> "表 " + table + " 必须且只能有一个带表注释的 CREATE TABLE");
        }
    }

    private String readMigration() throws IOException {
        InputStream input = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(MIGRATION_RESOURCE);
        assertNotNull(input, () -> "缺少 Flyway 基线资源: " + MIGRATION_RESOURCE);
        try (input) {
            String sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(sql.contains("CREATE TABLE"), "Flyway V1 必须包含建表语句");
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

    private String camelCaseToSnakeCase(String value) {
        return value.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}

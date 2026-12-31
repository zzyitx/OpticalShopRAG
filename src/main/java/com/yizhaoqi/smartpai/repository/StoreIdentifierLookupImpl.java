package com.yizhaoqi.smartpai.repository;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;

@Slf4j
@DependsOnDatabaseInitialization
class StoreIdentifierLookupImpl implements StoreIdentifierLookup {

    private final Set<String> indexedColumns;

    StoreIdentifierLookupImpl(DataSource dataSource) {
        indexedColumns = detectColumns(dataSource);
    }

    @Override
    public boolean supportsIndexedEquality(String column) {
        return indexedColumns.contains(column);
    }

    // 初始化时只核实一次 V1 的列排序规则，历史库可能仅改过部分列。
    // 等值条件用于索引定位，仍由原 lower 比较复核。未知规则或读取失败时只用原比较。
    private static Set<String> detectColumns(DataSource dataSource) {
        try (var connection = dataSource.getConnection()) {
            if (!"MySQL".equals(connection.getMetaData().getDatabaseProductName())) {
                return Set.of();
            }
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("""
                         SELECT CONCAT(table_name, '.', column_name)
                         FROM information_schema.columns
                         WHERE table_schema = DATABASE() AND collation_name = 'utf8mb4_0900_ai_ci'
                           AND (table_name, column_name) IN (('store_product', 'sku'),
                               ('store_inventory_stock', 'product_sku'), ('store_sales_bill', 'bill_no'))
                         """)) {
                Set<String> columns = new HashSet<>();
                while (rows.next()) {
                    columns.add(rows.getString(1));
                }
                return Set.copyOf(columns);
            }
        } catch (SQLException ex) {
            log.warn("无法核实门店编码列排序规则，保留原大小写匹配。SQLState={}", ex.getSQLState());
            return Set.of();
        }
    }
}

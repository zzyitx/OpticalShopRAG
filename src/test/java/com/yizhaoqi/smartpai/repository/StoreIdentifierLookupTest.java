package com.yizhaoqi.smartpai.repository;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StoreIdentifierLookupTest {

    @Test
    void onlyEnablesColumnsConfirmedByMetadata() throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("store_product.sku");

        var lookup = new StoreIdentifierLookupImpl(mysql(rows));

        assertTrue(lookup.supportsIndexedEquality("store_product.sku"));
        assertFalse(lookup.supportsIndexedEquality("store_inventory_stock.product_sku"));
        assertFalse(lookup.supportsIndexedEquality("store_sales_bill.bill_no"));
    }

    @Test
    void failedMetadataReadDiscardsPartialResultsWithoutRetryingOnLookups() throws SQLException {
        ResultSet rows = mock(ResultSet.class);
        when(rows.next()).thenReturn(true).thenThrow(new SQLException("读取中断", "08006"));
        when(rows.getString(1)).thenReturn("store_product.sku");
        DataSource source = mysql(rows);

        var lookup = new StoreIdentifierLookupImpl(source);

        assertFalse(lookup.supportsIndexedEquality("store_product.sku"));
        assertFalse(lookup.supportsIndexedEquality("store_inventory_stock.product_sku"));
        assertFalse(lookup.supportsIndexedEquality("store_sales_bill.bill_no"));
        verify(source).getConnection();
    }

    private DataSource mysql(ResultSet rows) throws SQLException {
        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        Statement statement = mock(Statement.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(rows);
        return source;
    }
}

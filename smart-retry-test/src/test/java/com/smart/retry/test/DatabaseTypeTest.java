package com.smart.retry.test;

import com.smart.retry.mybatis.DatabaseType;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DatabaseTypeTest {

    @Test
    void recognizesDatabaseProductsCaseInsensitively() throws SQLException {
        for (DatabaseType expected : new DatabaseType[] {
                DatabaseType.MYSQL,
                DatabaseType.POSTGRESQL,
                DatabaseType.ORACLE,
                DatabaseType.SQLSERVER,
                DatabaseType.H2,
                DatabaseType.SQLITE
        }) {
            DataSource dataSource = buildDataSource(expected.getName().toUpperCase());

            assertEquals(expected, DatabaseType.fromDataSource(dataSource));
        }
    }

    @Test
    void unknownProductReturnsUnknownWithoutClosingOwnConnection() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("CustomDB");

        assertEquals(DatabaseType.UNKNOWN, DatabaseType.fromDataSource(dataSource));
    }

    @Test
    void sqlFailureWrapsRetryException() throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("connection refused"));

        RuntimeException exception = assertThrows(RuntimeException.class,
                () -> DatabaseType.fromDataSource(dataSource));

        assertEquals("Failed to determine database type", exception.getMessage());
        assertTrue(exception.getCause() instanceof SQLException);
    }

    private DataSource buildDataSource(String productName) throws SQLException {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        DatabaseMetaData productNameProvider = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(productNameProvider);
        when(productNameProvider.getDatabaseProductName()).thenReturn(productName);
        return dataSource;
    }
}

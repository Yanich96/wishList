package ru.wishlist.web;

import java.sql.SQLException;
import java.sql.Connection;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ReadinessTest {
    @Test
    void readyWhenDatabaseAcceptsQueries() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:readiness", "sa", "");
        var response = new ReadinessApi(source).readiness();
        assertEquals(200, response.getStatusCode().value());
        assertEquals(Map.of("status", "UP"), response.getBody());
    }

    @Test
    void unavailableDatabaseReturns503WithoutLeakingConnectionDetails() {
        var source = new DriverManagerDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                throw new SQLException("secret-database-password");
            }
        };
        var response = new ReadinessApi(source).readiness();
        assertEquals(503, response.getStatusCode().value());
        assertEquals(Map.of("status", "DOWN"), response.getBody());
    }
}

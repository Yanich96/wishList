package ru.wishlist.tools;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ru.wishlist.persistence.PostgresServiceFactory;

/** Copies real H2 rows/BLOB sessions to PostgreSQL BYTEA and checks identity sequences. */
class MigrationPostgresIT extends H2MigrationTest {
    @Override
    protected DriverManagerDataSource destination() {
        return PostgresServiceFactory.newDataSource();
    }
}

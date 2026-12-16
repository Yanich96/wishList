package ru.wishlist.persistence;

import java.util.function.Supplier;
import javax.sql.DataSource;
import java.sql.SQLException;

import org.flywaydb.core.Flyway;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import ru.wishlist.contract.DomainException;

public final class Database {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Database.class);
    public final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public Database(DataSource dataSource) {
        String product;
        String schema;
        try (var connection = dataSource.getConnection()) {
            product = connection.getMetaData().getDatabaseProductName();
            schema = connection.getSchema();
        } catch (SQLException exception) {
            String state = exception.getSQLState();
            LOG.error("database_connection_failed sql_state={} error_type={}",
                    state != null && state.matches("[A-Z0-9]{5}") ? state : "unknown",
                    exception.getClass().getSimpleName());
            throw new IllegalStateException("Cannot initialize the database connection");
        }
        if ("PostgreSQL".equals(product)) {
            Flyway.configure().dataSource(dataSource).defaultSchema(schema)
                    .locations("classpath:db/migration/postgresql").cleanDisabled(true).load().migrate();
        } else if ("H2".equals(product)) {
            // H2 driver and schema are available only in the test classpath.
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        } else {
            throw new IllegalStateException("Unsupported database. Use PostgreSQL.");
        }
        jdbc = new JdbcTemplate(dataSource);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transactions.setTimeout(20);
    }

    public <T> T wishlists(Supplier<T> action) {
        return transactions.execute(status -> {
            lock("wishlists");
            return action.get();
        });
    }

    /** Bot registration and wishlist actions share one atomic, consistently ordered transaction. */
    public <T> T bot(Supplier<T> action) {
        return transactions.execute(status -> {
            lock("auth");
            lock("wishlists");
            return action.get();
        });
    }

    public <T> T auth(Supplier<T> action) {
        // Failed OTP counters must commit even when verification returns a domain error.
        Outcome<T> result = transactions.execute(status -> {
            lock("auth");
            try {
                return new Outcome<>(action.get(), null);
            } catch (DomainException exception) {
                return new Outcome<>(null, exception);
            }
        });
        if (result.failure() != null) {
            throw result.failure();
        }
        return result.value();
    }

    private void lock(String name) {
        jdbc.queryForObject("SELECT lock_name FROM ws_lock WHERE lock_name=? FOR UPDATE", String.class, name);
    }

    private record Outcome<T>(T value, DomainException failure) {}
}

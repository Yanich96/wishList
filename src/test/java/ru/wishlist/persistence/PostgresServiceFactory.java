package ru.wishlist.persistence;

import java.sql.DriverManager;
import java.time.Clock;
import java.util.Properties;
import java.util.UUID;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ru.wishlist.contract.ServiceFactory;
import ru.wishlist.contract.TelegramAuthService;
import ru.wishlist.contract.WishlistService;

/** Uses a fresh schema in an explicitly supplied disposable PostgreSQL database. */
public final class PostgresServiceFactory implements ServiceFactory {
    private final Database database = new Database(newDataSource());

    public static DriverManagerDataSource newDataSource() {
        String url = System.getenv("TEST_DATABASE_URL");
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalStateException("Set TEST_DATABASE_URL to a disposable PostgreSQL database");
        }
        String user = System.getenv().getOrDefault("TEST_DATABASE_USER", "wishlist_test");
        String password = System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", "");
        String schema = "test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        } catch (java.sql.SQLException exception) {
            throw new IllegalStateException("Cannot create an isolated PostgreSQL test schema");
        }
        var source = new DriverManagerDataSource(url, user, password);
        var properties = new Properties();
        properties.setProperty("currentSchema", schema);
        source.setConnectionProperties(properties);
        return source;
    }

    @Override
    public TelegramAuthService auth(Clock clock, TelegramAuthService.MessageSender sender,
                                    TelegramAuthService.CodeGenerator codes, AuthPolicy policy) {
        return new JdbcTelegramAuthentication(database, clock, sender, codes, policy,
                "postgres-contract-test-secret-do-not-use-in-production");
    }

    @Override
    public WishlistService wishlists(Clock clock) {
        return new JdbcWishlists(database, clock);
    }
}

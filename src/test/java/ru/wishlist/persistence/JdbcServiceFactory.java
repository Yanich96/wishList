package ru.wishlist.persistence;

import java.time.Clock;
import java.util.UUID;

import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.ServiceFactory;
import ru.wishlist.contract.TelegramAuthService;
import ru.wishlist.contract.WishlistService;

/** Isolated SQL factory used by the executable service contracts. */
public final class JdbcServiceFactory implements ServiceFactory {
    private final Database database;

    public JdbcServiceFactory() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", ""
        );
        database = new Database(source);
    }

    @Override
    public TelegramAuthService auth(
            Clock clock, TelegramAuthService.MessageSender sender,
            TelegramAuthService.CodeGenerator codes, AuthPolicy policy
    ) {
        return new JdbcTelegramAuthentication(database, clock, sender, codes, policy,
                "contract-test-secret-do-not-use-in-production");
    }

    @Override
    public WishlistService wishlists(Clock clock) {
        return new JdbcWishlists(database, clock);
    }
}

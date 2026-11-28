package ru.wishlist.web;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import ru.wishlist.persistence.PostgresServiceFactory;

/** Runs the complete HTTP/CSRF/session/Telegram API suite against real PostgreSQL. */
class PostgresHttpPostgresIT extends HttpApiTest {
    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        var source = PostgresServiceFactory.newDataSource();
        registry.add("spring.datasource.url", source::getUrl);
        registry.add("spring.datasource.username", source::getUsername);
        registry.add("spring.datasource.password", source::getPassword);
        registry.add("spring.datasource.hikari.data-source-properties.currentSchema",
                () -> source.getConnectionProperties().getProperty("currentSchema"));
    }
}

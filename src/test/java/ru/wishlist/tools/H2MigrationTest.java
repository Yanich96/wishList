package ru.wishlist.tools;

import java.time.Clock;
import java.time.ZoneId;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ru.wishlist.persistence.Database;
import ru.wishlist.persistence.JdbcWishlists;
import ru.wishlist.contract.WishlistService.CreateList;

import static org.junit.jupiter.api.Assertions.*;

class H2MigrationTest {
    @Test
    void copiesRelationsReservationsAndBinarySessionsWithoutChangingSource() throws Exception {
        var source = source();
        var destination = destination();
        var database = new Database(source);
        var target = new Database(destination);
        var service = new JdbcWishlists(database, Clock.systemUTC());
        UUID owner = UUID.randomUUID();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id) VALUES (?,?,?,?)",
                owner.toString(), "alice", "alice", 1001L);
        var list = service.create(owner, new CreateList("Переезд", null, null, ZoneId.of("Europe/Moscow")));
        var wish = service.addText(owner, list.id(), "Книга");
        var guest = service.openGuest("Гость", null);
        String share = service.share(owner, list.id());
        service.reserve(guest.token(), share, wish.id());
        database.jdbc.update("INSERT INTO SPRING_SESSION VALUES (?,?,?,?,?,?,?)", "primary", "session", 1L, 1L, 100, 1000L, "alice");
        byte[] bytes = new byte[]{0, 1, -1, 42};
        database.jdbc.update("INSERT INTO SPRING_SESSION_ATTRIBUTES VALUES (?,?,?)", "primary", "attribute", bytes);
        try (var from = source.getConnection(); var to = destination.getConnection()) {
            assertTrue(H2ToPostgresMigration.copy(from, to) > 0);
        }
        assertArrayEquals(bytes, target.jdbc.queryForObject("SELECT ATTRIBUTE_BYTES FROM SPRING_SESSION_ATTRIBUTES", byte[].class));
        assertEquals(1, new JdbcWishlists(target, Clock.systemUTC()).myReservations(guest.token(), share).size());
        assertEquals(1, service.myReservations(guest.token(), share).size());
        assertDoesNotThrow(() -> new JdbcWishlists(target, Clock.systemUTC()).addText(owner, list.id(), "После переноса"));
        try (var from = source.getConnection(); var to = destination.getConnection()) {
            assertThrows(IllegalStateException.class, () -> H2ToPostgresMigration.copy(from, to));
        }
        assertEquals(2, target.jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish", Integer.class));
    }

    private DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
    }

    protected DriverManagerDataSource destination() {
        return source();
    }
}

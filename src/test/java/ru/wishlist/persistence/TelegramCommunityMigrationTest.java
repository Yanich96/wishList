package ru.wishlist.persistence;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.*;

class TelegramCommunityMigrationTest {
    @Test
    void v4PreservesUsersWishesReservationsAndQueuedKeyboards() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/postgresql/V1__wishlist_and_sessions.sql"),
                new ClassPathResource("db/migration/postgresql/V2__login_username_and_owner_friendship.sql"),
                new ClassPathResource("db/migration/postgresql/V3__telegram_wish_editor.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id,telegram_username) VALUES ('account','Yana','yana',1001,'yana_62')");
        jdbc.update("INSERT INTO ws_list(id,title,zone_id) VALUES ('list','Праздник','UTC')");
        jdbc.update("INSERT INTO ws_owner(list_id,account_id) VALUES ('list','account')");
        jdbc.update("INSERT INTO ws_guest(token_hash,display_name) VALUES ('guest','Друг')");
        jdbc.update("INSERT INTO ws_wish(id,list_id,description,guest_hash) VALUES ('wish','list','Книга','guest')");
        jdbc.update("INSERT INTO ws_telegram_outbox(id,chat_id,message_text,reply_keyboard,available_at) VALUES ('queued',1001,'Уведомление','[[\"Мои вишлисты\"]]',0)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/postgresql/V4__telegram_registration_and_sharing.sql")).execute(source);
        assertEquals("Yana", jdbc.queryForObject("SELECT login FROM ws_account", String.class));
        assertEquals("guest", jdbc.queryForObject("SELECT guest_hash FROM ws_wish", String.class));
        assertEquals("[[\"Мои вишлисты\"]]", jdbc.queryForObject("SELECT reply_keyboard FROM ws_telegram_outbox", String.class));
        assertNull(jdbc.queryForObject("SELECT inline_keyboard FROM ws_telegram_outbox", String.class));
        assertNull(jdbc.queryForObject("SELECT callback_query_id FROM ws_telegram_outbox", String.class));
        jdbc.update("INSERT INTO ws_telegram_subscription(account_id,list_id,share_token) VALUES ('account','list','share')");
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("INSERT INTO ws_telegram_subscription(account_id,list_id,share_token) VALUES ('account','list','share')"));
    }
}

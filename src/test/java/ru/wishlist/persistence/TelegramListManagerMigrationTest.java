package ru.wishlist.persistence;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.*;

class TelegramListManagerMigrationTest {
    @Test
    void v5KeepsExistingUsersReservationsSubscriptionsAndRegistration() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/postgresql/V1__wishlist_and_sessions.sql"),
                new ClassPathResource("db/migration/postgresql/V2__login_username_and_owner_friendship.sql"),
                new ClassPathResource("db/migration/postgresql/V3__telegram_wish_editor.sql"),
                new ClassPathResource("db/migration/postgresql/V4__telegram_registration_and_sharing.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id) VALUES ('account','Yana','yana',1001)");
        jdbc.update("INSERT INTO ws_list(id,title,zone_id) VALUES ('list','Праздник','UTC')");
        jdbc.update("INSERT INTO ws_guest(token_hash,display_name) VALUES ('guest','Друг')");
        jdbc.update("INSERT INTO ws_wish(id,list_id,description,guest_hash) VALUES ('wish','list','Книга','guest')");
        jdbc.update("INSERT INTO ws_telegram_subscription(account_id,list_id,share_token) VALUES ('account','list','share')");
        jdbc.update("INSERT INTO ws_telegram_registration(chat_id,pending_share_token,expires_at) VALUES (2002,'share',100)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/postgresql/V5__telegram_list_creation_and_owners.sql")).execute(source);
        assertEquals("Yana", jdbc.queryForObject("SELECT login FROM ws_account", String.class));
        assertEquals("guest", jdbc.queryForObject("SELECT guest_hash FROM ws_wish", String.class));
        assertEquals("share", jdbc.queryForObject("SELECT share_token FROM ws_telegram_subscription", String.class));
        assertEquals("share", jdbc.queryForObject("SELECT pending_share_token FROM ws_telegram_registration", String.class));
        jdbc.update("INSERT INTO ws_telegram_list_dialog(chat_id,account_id,step,expires_at) VALUES (1001,'account','TITLE',100)");
        jdbc.update("INSERT INTO ws_telegram_owner_offer(chat_id,invitation_token,expires_at) VALUES (2002,'invitation',100)");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_owner_offer", Integer.class));
    }
}

package ru.wishlist.persistence;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.*;

class TelegramEditorMigrationTest {
    @Test
    void v3KeepsExistingQueuedMessagesAndAddsPersistentDialogAndKeyboard() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/postgresql/V1__wishlist_and_sessions.sql"),
                new ClassPathResource("db/migration/postgresql/V2__login_username_and_owner_friendship.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        jdbc.update("INSERT INTO ws_telegram_outbox(id,chat_id,message_text,available_at) VALUES ('old',1001,'Старое уведомление',0)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/postgresql/V3__telegram_wish_editor.sql")).execute(source);
        assertEquals("Старое уведомление", jdbc.queryForObject("SELECT message_text FROM ws_telegram_outbox WHERE id='old'", String.class));
        assertNull(jdbc.queryForObject("SELECT reply_keyboard FROM ws_telegram_outbox WHERE id='old'", String.class));
        jdbc.update("INSERT INTO ws_telegram_dialog(chat_id,step,expires_at) VALUES (1001,'CHOOSING',100)");
        jdbc.update("INSERT INTO ws_telegram_choice(chat_id,label,list_id) VALUES (1001,'Праздник','list-id')");
        jdbc.update("DELETE FROM ws_telegram_dialog WHERE chat_id=1001");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_choice", Integer.class));
    }
}

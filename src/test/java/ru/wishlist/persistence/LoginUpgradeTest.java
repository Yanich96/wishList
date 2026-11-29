package ru.wishlist.persistence;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.*;

class LoginUpgradeTest {
    @Test
    void upgradeRecoversOnlyConfirmedUnambiguousHandlesAndKeepsOldInvitationsIndependent() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/postgresql/V1__wishlist_and_sessions.sql")).execute(source);
        var jdbc = new JdbcTemplate(source);
        for (int id = 1; id <= 4; id++) {
            jdbc.update("INSERT INTO ws_account VALUES (?, ?, ?, ?)", "account" + id, "user" + id, "user" + id, id);
        }
        attempt(jdbc, "first", 1, "@OldName", true, 1);
        attempt(jdbc, "latest", 1, "@Alice", true, 2);
        attempt(jdbc, "unconfirmed", 1, "@FakeName", false, 3);
        attempt(jdbc, "duplicate1", 2, "@Shared", true, 1);
        attempt(jdbc, "duplicate2", 3, "@shared", true, 1);
        jdbc.update("INSERT INTO ws_invitation(token, kind, sender_id, expires_at) VALUES ('old', 'FRIEND', 'account1', 100)");

        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/postgresql/V2__login_username_and_owner_friendship.sql")).execute(source);

        assertEquals("alice", jdbc.queryForObject("SELECT telegram_username FROM ws_account WHERE telegram_id=1", String.class));
        for (int id = 2; id <= 4; id++) {
            assertNull(jdbc.queryForObject("SELECT telegram_username FROM ws_account WHERE telegram_id=?", String.class, id));
        }
        assertFalse(jdbc.queryForObject("SELECT add_as_friend FROM ws_invitation WHERE token='old'", Boolean.class));
    }

    private void attempt(JdbcTemplate jdbc, String id, long telegram, String hint, boolean consumed, long sentAt) {
        jdbc.update("""
                INSERT INTO ws_login_attempt(id, login, telegram_hint, browser_id, start_token,
                    expires_at, created_at, telegram_id, sent_at, consumed)
                VALUES (?, 'user', ?, 'browser', ?, 100, ?, ?, ?, ?)
                """, id, hint, id, sentAt, telegram, sentAt, consumed);
    }
}

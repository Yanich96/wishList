package ru.wishlist.persistence;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.ServiceFactory.AuthPolicy;
import ru.wishlist.contract.TelegramAuthService.*;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.DomainException.Code.*;

class LoginIdentityTest {
    private Database database;
    private JdbcTelegramAuthentication auth;
    private final List<Long> recipients = new ArrayList<>();
    private static final UUID ALICE = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        database = new Database(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        auth = new JdbcTelegramAuthentication(database, Clock.systemUTC(), (chat, code) -> recipients.add(chat),
                () -> "123456", new AuthPolicy("wishlist_test_bot", "test-secret", Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofMinutes(1), 5), "local-test-otp-secret-32-characters");
    }

    @ParameterizedTest
    @ValueSource(strings = {"alice", "Alice", "@Alice", " @ALICE "})
    void existingPairLogsIntoSameAccountAndKeepsLists(String storedUsername) {
        account(ALICE, "alice", 1001, storedUsername);
        var lists = new JdbcWishlists(database, Clock.systemUTC());
        var list = lists.create(ALICE, new ru.wishlist.contract.WishlistService.CreateList(
                "Существующий список", null, null, java.time.ZoneId.of("Europe/Moscow")));

        Challenge challenge = auth.begin(new LoginRequest("ALICE", "@AlIcE", "browser"));
        assertTrue(challenge.codeSent());
        assertEquals(List.of(1001L), recipients);
        Account loggedIn = auth.verify(challenge.id(), "browser", "123456");
        assertEquals(ALICE, loggedIn.id());
        assertEquals(list.id(), lists.readAsOwner(loggedIn.id(), list.id()).id());
        assertEquals(1, database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_account", Integer.class));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"alice", "@ALICE"})
    void existingLoginWithNewUsernameNeverCreatesChallengeOrSendsCode(String storedUsername) {
        account(ALICE, "alice", 1001, storedUsername);
        reject(LOGIN_TAKEN, "alice", "@new_person");
    }

    @Test
    void newLoginWithRegisteredTelegramAndPairFromDifferentAccountsAreRejected() {
        account(ALICE, "alice", 1001, "alice");
        account(UUID.randomUUID(), "bob", 1002, "bob");
        reject(LOGIN_MISMATCH, "new_login", "ALICE");
        reject(LOGIN_TAKEN, "alice", "@bob");
    }

    @Test
    void bothNewValuesCreateFirstContactChallengeWithoutSendingCodeBeforeStart() {
        Challenge challenge = auth.begin(new LoginRequest("new_login", "new_person", "browser"));
        assertFalse(challenge.codeSent());
        assertTrue(recipients.isEmpty());
        assertEquals(1, database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_login_attempt", Integer.class));
    }

    private void account(UUID id, String login, long telegram, String username) {
        database.jdbc.update("INSERT INTO ws_account(id, login, login_key, telegram_id, telegram_username) VALUES (?, ?, ?, ?, ?)",
                id.toString(), login, login, telegram, username);
    }

    private void reject(DomainException.Code code, String login, String username) {
        assertEquals(code, assertThrows(DomainException.class,
                () -> auth.begin(new LoginRequest(login, username, "browser"))).code());
        assertTrue(recipients.isEmpty());
        assertEquals(0, database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_login_attempt", Integer.class));
    }
}

package ru.wishlist.persistence;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.ServiceFactory.AuthPolicy;
import ru.wishlist.contract.TelegramAuthService.*;
import ru.wishlist.contract.WishlistService.*;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.DomainException.Code.*;

class SqlPersistenceTest {
    @TempDir
    Path directory;

    @Test
    void listsGuestsFriendsAndReservationsSurviveRecreatingServices() {
        Database firstDatabase = database();
        var first = new JdbcWishlists(firstDatabase, Clock.systemUTC());
        UUID owner = UUID.randomUUID();
        UUID friend = UUID.randomUUID();
        ListView list = first.create(owner, new CreateList("Память", null, null, ZoneId.of("Europe/Moscow")));
        first.acceptFriend(friend, first.inviteFriend(owner).token());
        first.addFriendAsOwner(owner, list.id(), friend);
        UUID item = first.addText(owner, list.id(), "Ужин вместе").id();
        String share = first.share(owner, list.id());
        String profile = first.shareProfile(owner);
        GuestSession guest = first.openGuest("Катя", null);
        first.reserve(guest.token(), share, item);

        var restarted = new JdbcWishlists(database(), Clock.systemUTC());

        assertEquals(2, restarted.readAsOwner(owner, list.id()).owners().size());
        assertTrue(restarted.friends(friend).contains(owner));
        assertEquals(list.id(), restarted.readProfile(profile, 0, 20).items().getFirst().list().id());
        assertTrue(restarted.sharedContents(share).textWishes().isEmpty());
        assertEquals(item, restarted.myReservations(guest.token(), share).getFirst().id());
        restarted.cancelReservation(guest.token(), share, item);
        assertEquals(item, restarted.sharedContents(share).textWishes().getFirst().id());
    }

    @Test
    void otpAttemptAndAccountSurviveRestartAndWrongAttemptsCommit() {
        List<String> codes = new ArrayList<>();
        var first = authentication(database(), codes);
        Challenge challenge = first.begin(new LoginRequest("alice", "@alice", "browser"));
        first.onBotStart("test-secret", new BotStart(1, start(challenge), 8000000001L, 8000000001L, "alice", true));
        DomainException wrong = assertThrows(DomainException.class,
                () -> first.verify(challenge.id(), "browser", "000000"));
        assertEquals(INVALID_CODE, wrong.code());

        Database restartedDatabase = database();
        assertEquals(1, restartedDatabase.jdbc.queryForObject(
                "SELECT failed_attempts FROM ws_login_attempt WHERE id=?", Integer.class, challenge.id().toString()
        ));
        var restarted = authentication(restartedDatabase, codes);
        Account account = restarted.verify(challenge.id(), "browser", codes.getLast());
        assertEquals(account, authentication(database(), codes).account(account.id()));
        assertNull(restartedDatabase.jdbc.queryForObject(
                "SELECT code_hash FROM ws_login_attempt WHERE id=?", String.class, challenge.id().toString()
        ));
    }

    @Test
    void twoIndependentServiceInstancesStillEnforceReservationLimit() throws Exception {
        var first = new JdbcWishlists(database(), Clock.systemUTC());
        var second = new JdbcWishlists(database(), Clock.systemUTC());
        UUID owner = UUID.randomUUID();
        var list = first.create(owner, new CreateList("Гонка", null, null, ZoneId.of("Europe/Moscow")));
        String share = first.share(owner, list.id());
        GuestSession guest = first.openGuest("Гость", null);
        List<UUID> items = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            items.add(first.addText(owner, list.id(), "Подарок " + index).id());
        }
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<Boolean>>();
            for (int index = 0; index < 4; index++) {
                JdbcWishlists service = index % 2 == 0 ? first : second;
                UUID item = items.get(index);
                futures.add(executor.submit(() -> {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    try {
                        service.reserve(guest.token(), share, item);
                        return true;
                    } catch (DomainException exception) {
                        assertEquals(RESERVATION_LIMIT, exception.code());
                        return false;
                    }
                }));
            }
            start.countDown();
            int successes = 0;
            for (var future : futures) {
                if (future.get(15, TimeUnit.SECONDS)) {
                    successes++;
                }
            }
            assertEquals(3, successes);
        }
        assertEquals(3, second.activeReservationCount(guest.token(), share));
    }

    @Test
    void guestTokenIsStoredAsHashAndCanBeLinkedToAnAuthenticatedOwner() {
        Database database = database();
        var lists = new JdbcWishlists(database, Clock.systemUTC());
        UUID owner = UUID.randomUUID();
        var list = lists.create(owner, new CreateList("Мой список", null, null, ZoneId.of("Europe/Moscow")));
        String share = lists.share(owner, list.id());
        UUID item = lists.addText(owner, list.id(), "Подарок").id();
        GuestSession guest = lists.openGuest("До входа", null);
        lists.reserve(guest.token(), share, item);

        assertNotEquals(guest.token(), database.jdbc.queryForObject("SELECT token_hash FROM ws_guest", String.class));
        lists.attachGuestAccount(guest.token(), owner);
        assertTrue(lists.sharedContents(share).textWishes().stream().anyMatch(wish -> wish.id().equals(item)));
        assertEquals(OWN_LIST, assertThrows(DomainException.class,
                () -> lists.reserve(guest.token(), share, item)).code());
    }

    private Database database() {
        return new Database(new DriverManagerDataSource(
                "jdbc:h2:file:" + directory.resolve("database") + ";DB_CLOSE_ON_EXIT=FALSE;LOCK_TIMEOUT=10000", "sa", ""
        ));
    }

    private JdbcTelegramAuthentication authentication(Database database, List<String> codes) {
        return new JdbcTelegramAuthentication(database, Clock.systemUTC(), (chat, code) -> codes.add(code),
                () -> "123456", new AuthPolicy("wishlist_test_bot", "test-secret", Duration.ofMinutes(10),
                Duration.ofMinutes(5), Duration.ofSeconds(60), 5), "persistent-test-secret-32-characters");
    }

    private String start(Challenge challenge) {
        return challenge.botStartUrl().getRawQuery().substring(6);
    }
}

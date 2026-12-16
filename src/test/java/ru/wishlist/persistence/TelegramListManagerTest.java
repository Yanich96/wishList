package ru.wishlist.persistence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.WishlistService.CreateList;

import static org.junit.jupiter.api.Assertions.*;

class TelegramListManagerTest {
    private Database database;
    private JdbcWishlists lists;
    private TelegramWishlistBot bot;
    private final MutableClock clock = new MutableClock();
    private UUID owner;
    private UUID second;
    private UUID third;
    private long update;

    @BeforeEach
    void setup() {
        database = new Database(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", ""));
        lists = new JdbcWishlists(database, clock);
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        owner = account("owner", 101);
        second = account("second", 202);
        third = account("third", 303);
    }

    @Test
    void createsListWithAllWebsiteFieldsOnlyAfterConfirmationThenAcceptsWishes() {
        draft("Мой день рождения", "25.12.2030", "2030-12-26", "Asia/Novosibirsk");
        assertEquals(0, lists.owned(owner, 0, 100).total());
        message(101, "Создать вишлист");
        var list = lists.owned(owner, 0, 100).items().getFirst();
        assertEquals("Мой день рождения", list.title());
        assertEquals(LocalDate.parse("2030-12-25"), list.occasionDate());
        assertEquals(LocalDate.parse("2030-12-26"), list.expiresOn());
        assertEquals(ZoneId.of("Asia/Novosibirsk"), list.zone());
        for (String text : new String[]{"Добавить желание", "Книга", "Без ссылки", "Без цены", "Сохранить желание"}) message(101, text);
        assertEquals("Книга", lists.ownerContents(owner, list.id()).textWishes().getFirst().text());
    }

    @Test
    void supportsNoOccasionAndInfiniteLifetimeAndDuplicateSaveDoesNotCreateAnotherList() {
        draft("Бессрочные желания", "Без даты", "Бессрочно", "UTC");
        long id = ++update;
        assertTrue(bot.onMessage(id, 101, 101, true, "owner", "Создать вишлист"));
        assertTrue(bot.onMessage(id, 101, 101, true, "owner", "Создать вишлист"));
        message(101, "Создать вишлист");
        assertEquals(1, lists.owned(owner, 0, 100).total());
        var list = lists.owned(owner, 0, 100).items().getFirst();
        assertNull(list.occasionDate());
        assertNull(list.expiresOn());
    }

    @Test
    void invalidNamesCalendarDatesExpirationOrderingAndZoneAreRetriedAtSameStep() {
        message(101, TelegramListManager.NEW);
        message(101, "x".repeat(121));
        assertEquals("TITLE", step());
        message(101, "Праздник");
        message(101, "31.02.2030");
        assertEquals("OCCASION", step());
        message(101, "25.12.2030");
        message(101, "2030-12-24");
        message(101, "2030-12-25");
        assertEquals("EXPIRATION", step());
        message(101, "26.12.2030");
        message(101, "not-a-timezone");
        assertEquals("ZONE", step());
        message(101, "Europe/Moscow");
        assertEquals("CONFIRM", step());
        assertEquals(0, lists.owned(owner, 0, 100).total());
    }

    @Test
    void expirationUsesSelectedTimezoneAndIsRecheckedOnSaveAfterMidnight() {
        clock.now = Instant.parse("2030-01-10T23:30:00Z");
        draft("Праздник", "Без даты", "2030-01-10", "Europe/Moscow");
        assertEquals("EXPIRATION", step());
        message(101, "/cancel");
        clock.now = Instant.parse("2030-01-11T20:59:00Z");
        draft("Праздник", "Без даты", "2030-01-11", "Europe/Moscow");
        assertEquals("CONFIRM", step());
        clock.advance(Duration.ofMinutes(2));
        message(101, "Создать вишлист");
        assertEquals("EXPIRATION", step());
        assertEquals(0, lists.owned(owner, 0, 100).total());
    }

    @Test
    void draftsSurviveRestartButCancelNavigationAndExpiryDoNotCreateLists() {
        message(101, TelegramListManager.NEW);
        message(101, "Мой праздник");
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        message(101, "Без даты");
        assertEquals("EXPIRATION", step());
        message(101, "/cancel");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_telegram_list_dialog"));
        message(101, TelegramListManager.NEW);
        message(101, "Мои вишлисты");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_telegram_list_dialog"));
        message(101, TelegramListManager.NEW);
        clock.advance(Duration.ofMinutes(31));
        message(101, "Не сохранять");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_telegram_list_dialog"));
        assertEquals(0, lists.owned(owner, 0, 100).total());
    }

    @Test
    void invitationRequiresExplicitAcceptanceAndOptionalFriendshipCanBeDeclined() {
        UUID list = create();
        String token = invitation(list, false);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        message(202, "/start ow_" + token);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        callback(202, "owner:" + token);
        assertEquals(2, lists.readAsOwner(owner, list).owners().size());
        assertTrue(lists.friends(owner).isEmpty());
        message(202, "Добавить желание");
        message(202, "Совместный подарок");
        message(202, "Без ссылки");
        message(202, "Без цены");
        message(202, "Сохранить желание");
        assertEquals(1, lists.ownerContents(owner, list).textWishes().size());
    }

    @Test
    void acceptingFriendOptionAddsBothUsersAsFriendsOnlyWhenInviteIsAccepted() {
        UUID list = create();
        String token = invitation(list, true);
        assertTrue(lists.friends(owner).isEmpty());
        message(202, "/start ow_" + token);
        assertTrue(text(202).contains("станете друзьями") || text(202).contains("также станете друзьями"));
        callback(202, "owner:" + token);
        assertTrue(lists.friends(owner).contains(second));
        assertTrue(lists.friends(second).contains(owner));
    }

    @Test
    void recipientMayRejectAndNewUserCanRegisterBeforeViewingAndAcceptingOffer() {
        UUID list = create();
        String token = invitation(list, false);
        message(202, "/start ow_" + token);
        callback(202, "decline:" + token);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        message(404, "/start ow_" + token);
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        message(404, "new_user");
        assertEquals(1, count("SELECT COUNT(*) FROM ws_account WHERE telegram_id=404"));
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        callback(404, "offer:" + token);
        callback(404, "owner:" + token);
        assertEquals(2, lists.readAsOwner(owner, list).owners().size());
    }

    @Test
    void oldForgedOrOwnInvitationsNeverAddUnexpectedOwners() {
        UUID list = create();
        String token = invitation(list, false);
        callback(202, "owner:" + token); // Has not opened the link in this chat.
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        message(101, "/start ow_" + token);
        callback(101, "owner:" + token);
        assertTrue(text(101).contains("уже владелец"));
        message(202, "/start ow_" + token);
        clock.advance(Duration.ofMinutes(31));
        callback(202, "owner:" + token);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        clock.advance(Duration.ofDays(1));
        message(202, "/start ow_" + token);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
    }

    @Test
    void existingReservationMustBeCancelledBeforeBecomingCoownerAndThirdOwnerIsRejected() {
        UUID list = create();
        var gift = lists.addText(owner, list, "Книга");
        String share = lists.share(owner, list);
        lists.reserveFromTelegram(second, share, gift.id());
        String token = invitation(list, false);
        message(202, "/start ow_" + token);
        callback(202, "owner:" + token);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        lists.cancelFromTelegram(second, share, gift.id());
        callback(202, "owner:" + token);
        assertEquals(2, lists.readAsOwner(owner, list).owners().size());
        message(101, "Мои вишлисты");
        choose(list);
        message(101, TelegramListManager.INVITE);
        assertTrue(text(101).contains("уже два владельца"));
        assertEquals(1, count("SELECT COUNT(*) FROM ws_invitation"));
    }

    @Test
    void twoSimultaneousAcceptancesCannotCreateThirdOwner() throws Exception {
        UUID list = create();
        String first = invitation(list, false);
        String secondToken = invitation(list, false);
        message(202, "/start ow_" + first);
        message(303, "/start ow_" + secondToken);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var a = executor.submit(() -> bot.onCallback(9001, 202, 202, true, "a", "owner:" + first));
            var b = executor.submit(() -> bot.onCallback(9002, 303, 303, true, "b", "owner:" + secondToken));
            assertTrue(a.get(10, TimeUnit.SECONDS));
            assertTrue(b.get(10, TimeUnit.SECONDS));
        }
        assertEquals(2, lists.readAsOwner(owner, list).owners().size());
    }

    @Test
    void failureToQueueCreatedListReplyRollsBackListAndKeepsDraft() {
        draft("Не сохранить частично", "Без даты", "Бессрочно", "UTC");
        database.jdbc.execute("DROP TABLE ws_telegram_outbox");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> message(101, "Создать вишлист"));
        assertEquals(0, lists.owned(owner, 0, 100).total());
        assertEquals("CONFIRM", step());
    }

    @Test
    void losingOwnershipBeforeFriendAnswerPreventsIssuingInvite() {
        UUID list = create();
        message(101, "Мои вишлисты");
        choose(list);
        message(101, TelegramListManager.INVITE);
        database.jdbc.update("DELETE FROM ws_owner WHERE account_id=? AND list_id=?", owner.toString(), list.toString());
        message(101, "Нет, только совладелец");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_invitation"));
    }

    @Test
    void archivedListCannotGainOwnerAndFailedAcceptanceDoesNotConsumeInvitation() {
        UUID list = create();
        String token = invitation(list, false);
        message(202, "/start ow_" + token);
        lists.changeExpiration(owner, list, LocalDate.now(clock));
        // Advance beyond midnight but keep the chat offer alive to exercise the list's own expiry.
        clock.advance(Duration.ofDays(1));
        database.jdbc.update("UPDATE ws_invitation SET expires_at=? WHERE token=?", clock.millis() + 1800000, token);
        database.jdbc.update("UPDATE ws_telegram_owner_offer SET expires_at=? WHERE chat_id=202", clock.millis() + 1800000);
        callback(202, "owner:" + token);
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        assertFalse(database.jdbc.queryForObject("SELECT used FROM ws_invitation WHERE token=?", Boolean.class, token));
    }

    @Test
    void failureToQueueAcceptanceRollsBackOwnerFriendshipAndInvitationUse() {
        UUID list = create();
        String token = invitation(list, true);
        message(202, "/start ow_" + token);
        database.jdbc.execute("ALTER TABLE ws_telegram_outbox ADD CONSTRAINT fail_acceptance_reply CHECK (message_text NOT LIKE 'Теперь вы совладелец%')");
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> bot.onCallback(++update, 202, 202, true, "accept", "owner:" + token));
        assertEquals(1, lists.readAsOwner(owner, list).owners().size());
        assertTrue(lists.friends(owner).isEmpty());
        assertFalse(database.jdbc.queryForObject("SELECT used FROM ws_invitation WHERE token=?", Boolean.class, token));
    }

    private void draft(String title, String occasion, String expiry, String zone) {
        for (String text : new String[]{TelegramListManager.NEW, title, occasion, expiry, zone}) message(101, text);
    }

    private UUID create() {
        return lists.create(owner, new CreateList("Мой праздник", null, null, ZoneId.of("UTC"))).id();
    }

    private String invitation(UUID list, boolean friend) {
        var before = database.jdbc.queryForList("SELECT token FROM ws_invitation", String.class);
        message(101, "Мои вишлисты");
        choose(list);
        message(101, TelegramListManager.INVITE);
        message(101, friend ? "Да, добавить в друзья" : "Нет, только совладелец");
        return database.jdbc.queryForList("SELECT token FROM ws_invitation", String.class).stream()
                .filter(token -> !before.contains(token)).findFirst().orElseThrow();
    }

    private void choose(UUID list) {
        message(101, database.jdbc.queryForObject("SELECT label FROM ws_telegram_choice WHERE chat_id=101 AND list_id=?", String.class, list.toString()));
    }

    private UUID account(String name, long chat) {
        UUID id = UUID.randomUUID();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id,telegram_username) VALUES (?,?,?,?,?)", id.toString(), name, name, chat, name);
        return id;
    }

    private void message(long chat, String text) {
        assertTrue(bot.onMessage(++update, chat, chat, true, "user_" + chat, text));
    }

    private void callback(long chat, String data) {
        long id = ++update;
        assertTrue(bot.onCallback(id, chat, chat, true, "callback" + id, data));
        int count = count("SELECT COUNT(*) FROM ws_telegram_outbox");
        assertTrue(bot.onCallback(id, chat, chat, true, "callback" + id, data));
        assertEquals(count, count("SELECT COUNT(*) FROM ws_telegram_outbox"));
    }

    private String step() {
        return database.jdbc.queryForObject("SELECT step FROM ws_telegram_list_dialog WHERE chat_id=101", String.class);
    }

    private int count(String sql) { return database.jdbc.queryForObject(sql, Integer.class); }

    private String text(long chat) {
        return String.join("\n", database.jdbc.queryForList("SELECT message_text FROM ws_telegram_outbox WHERE chat_id=? ORDER BY sequence_id", String.class, chat));
    }

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2030-01-10T12:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    }
}

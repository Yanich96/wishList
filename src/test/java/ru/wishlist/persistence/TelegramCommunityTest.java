package ru.wishlist.persistence;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.ServiceFactory.AuthPolicy;
import ru.wishlist.contract.TelegramAuthService.LoginRequest;
import ru.wishlist.contract.WishlistService.CreateList;

import static org.junit.jupiter.api.Assertions.*;

class TelegramCommunityTest {
    private Database database;
    private JdbcWishlists lists;
    private TelegramWishlistBot bot;
    private final MutableClock clock = new MutableClock();
    private long update;
    private UUID owner;
    private UUID friend;
    private UUID another;
    private UUID list;
    private String token;

    @BeforeEach
    void setup() {
        database = new Database(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", ""));
        lists = new JdbcWishlists(database, clock);
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        owner = account("owner", 101);
        friend = account("friend", 202);
        another = account("another", 303);
        list = lists.create(owner, new CreateList("День рождения", null, null, ZoneId.of("UTC"))).id();
        token = lists.share(owner, list);
    }

    @Test
    void newUserRegistersInBotAndCanThenSignInOnWebsiteWithEitherUsernameForm() {
        message(404, "New_User", "/start");
        assertTrue(text(404).contains("Придумайте логин"));
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        message(404, "New_User", "Yana_62");
        assertEquals("Yana_62", database.jdbc.queryForObject("SELECT login FROM ws_account WHERE telegram_id=404", String.class));
        assertEquals("new_user", database.jdbc.queryForObject("SELECT telegram_username FROM ws_account WHERE telegram_id=404", String.class));
        var policy = new AuthPolicy("wishlist_tests_bot", "test_secret", Duration.ofMinutes(10), Duration.ofMinutes(5), Duration.ofMinutes(1), 5);
        var auth = new JdbcTelegramAuthentication(database, clock, (chat, code) -> {}, () -> "123456", policy, "test_otp_secret_32_characters_long");
        for (String hint : List.of("@NEW_USER", "new_user")) {
            var challenge = auth.begin(new LoginRequest("yana_62", hint, UUID.randomUUID().toString()));
            assertTrue(challenge.codeSent());
            assertEquals("Yana_62", auth.verify(challenge.id(),
                    database.jdbc.queryForObject("SELECT browser_id FROM ws_login_attempt WHERE id=?", String.class, challenge.id().toString()), "123456").login());
        }
    }

    @Test
    void occupiedAndInvalidLoginPromptForRetryAndDuplicateWebhookDoesNotDuplicateRegistration() {
        message(404, "new_user", "/start");
        message(404, "new_user", "OwNeR");
        assertTrue(text(404).contains("уже занят"));
        message(404, "new_user", "яна");
        assertTrue(text(404).contains("3–40"));
        assertEquals(0, count("SELECT COUNT(*) FROM ws_account WHERE telegram_id=404"));
        long save = ++update;
        assertTrue(bot.onMessage(save, 404, 404, true, "new_user", "Yana"));
        assertTrue(bot.onMessage(save, 404, 404, true, "new_user", "Yana"));
        assertEquals(1, count("SELECT COUNT(*) FROM ws_account WHERE telegram_id=404"));
        clearMessages();
        message(404, "new_user", "/start");
        assertFalse(text(404).contains("Придумайте логин"));
    }

    @Test
    void usernameReuseNeverSignsIntoPreviousOwnersAccountAndPrivateChatIsRequired() {
        assertFalse(bot.onMessage(++update, 404, -99, false, "owner", "/start"));
        assertFalse(bot.onMessage(++update, 404, 101, true, "owner", "/start"));
        message(404, null, "/start");
        assertTrue(text(404).contains("настройках Telegram"));
        message(404, "owner", "/start");
        message(404, "owner", "new_owner");
        assertEquals("owner", database.jdbc.queryForObject("SELECT login FROM ws_account WHERE telegram_id=101", String.class));
        assertNull(database.jdbc.queryForObject("SELECT telegram_username FROM ws_account WHERE telegram_id=101", String.class));
        assertEquals("new_owner", database.jdbc.queryForObject("SELECT login FROM ws_account WHERE telegram_id=404", String.class));
    }

    @Test
    void pendingSharedLinkSurvivesRestartAndRegistrationAddsOnlyThatListWithoutFriendship() {
        message(404, "new_user", "/start wl_" + token);
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        message(404, "new_user", "new_user");
        assertEquals(1, count("SELECT COUNT(*) FROM ws_telegram_subscription"));
        assertEquals(list.toString(), database.jdbc.queryForObject("SELECT list_id FROM ws_telegram_subscription", String.class));
        assertEquals(0, count("SELECT COUNT(*) FROM ws_friend"));
        message(404, "new_user", TelegramCommunity.FRIENDS);
        assertTrue(keyboards(404).contains("День рождения"));
    }

    @Test
    void cancelledOrExpiredRegistrationDoesNotCreateAccountOrReuseExpiredInvite() {
        message(404, "new_user", "/start wl_" + token);
        message(404, "new_user", "/cancel");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_telegram_registration"));
        message(404, "new_user", "/start wl_" + token);
        clock.advance(Duration.ofMinutes(31));
        message(404, "new_user", "new_user");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_account WHERE telegram_id=404"));
        message(404, "new_user", "new_user");
        assertEquals(0, count("SELECT COUNT(*) FROM ws_telegram_subscription"));
    }

    @Test
    void ownerGetsBotLinkAndTelegramShareChooserFromSelectedList() {
        message(101, "owner", "Мои вишлисты");
        String choice = database.jdbc.queryForObject("SELECT label FROM ws_telegram_choice WHERE chat_id=101 AND list_id=?", String.class, list.toString());
        message(101, "owner", choice);
        message(101, "owner", TelegramCommunity.SHARE);
        String link = bot.shareLink(owner, list);
        assertEquals("https://t.me/wishlist_tests_bot?start=wl_" + token, link);
        assertTrue(text(101).contains(link));
        assertTrue(keyboards(101).contains("https://t.me/share/url?url="));
        assertThrows(ru.wishlist.contract.DomainException.class, () -> bot.shareLink(friend, list));
    }

    @Test
    void reservationNotifiesBothOwnersHidesGiftFromOtherPeopleAndCanBeCancelled() {
        lists.acceptOwner(another, lists.inviteOwner(owner, list).token());
        var gift = lists.addProduct(owner, list, "Книга", URI.create("https://ozon.ru/product/book"), new BigDecimal("1500.50"));
        subscribe(202);
        UUID outsider = account("outsider", 505);
        subscribe(505);
        callback(202, "book:" + gift.id());
        assertTrue(lists.sharedContents(token).marketplaceGroups().isEmpty());
        assertTrue(text(101).contains("забронировали подарок"));
        assertTrue(text(303).contains("забронировали подарок"));
        clearMessages();
        callback(505, "view:" + list + ":0");
        assertFalse(text(505).contains("Книга"));
        callback(202, "mine:" + list + ":0");
        assertTrue(text(202).contains("Книга"));
        assertTrue(keyboards(202).contains("Отменить бронь"));
        assertTrue(lists.telegramReservations(outsider, token).isEmpty());
        callback(202, "cancel:" + gift.id());
        assertEquals(1, lists.sharedContents(token).marketplaceGroups().size());
        assertTrue(lists.telegramReservations(friend, token).isEmpty());
    }

    @Test
    void threeGiftLimitAndIdentitySurviveRestartAndOldButtonsAreIdempotent() {
        subscribe(202);
        var ids = java.util.stream.IntStream.range(0, 4).mapToObj(i -> lists.addText(owner, list, "Подарок " + i).id()).toList();
        callback(202, "book:" + ids.getFirst());
        int notifications = count("SELECT COUNT(*) FROM ws_telegram_outbox WHERE chat_id=101");
        callback(202, "book:" + ids.getFirst());
        assertEquals(notifications, count("SELECT COUNT(*) FROM ws_telegram_outbox WHERE chat_id=101"));
        bot = new TelegramWishlistBot(database, clock, "wishlist_tests_bot");
        callback(202, "book:" + ids.get(1));
        callback(202, "book:" + ids.get(2));
        callback(202, "book:" + ids.get(3));
        assertEquals(3, lists.telegramReservations(friend, token).size());
        assertTrue(text(202).contains("до 3 подарков"));
        callback(202, "cancel:" + ids.getFirst());
        callback(202, "book:" + ids.get(3));
        assertEquals(3, lists.telegramReservations(friend, token).size());
        assertEquals(1, count("SELECT COUNT(*) FROM ws_telegram_guest"));
    }

    @Test
    void forgedButtonsCannotReadUnsharedListsCancelAnothersBookingOrReserveOwnGift() {
        var gift = lists.addText(owner, list, "Секрет");
        callback(202, "view:" + list + ":0");
        assertFalse(text(202).contains("Секрет"));
        callback(202, "book:" + gift.id());
        assertTrue(lists.telegramReservations(friend, token).isEmpty());
        subscribe(202);
        subscribe(303);
        callback(202, "book:" + gift.id());
        callback(303, "cancel:" + gift.id());
        assertEquals(1, lists.telegramReservations(friend, token).size());
        subscribe(101);
        callback(101, "book:" + gift.id());
        assertTrue(text(101).contains("собственного вишлиста"));
    }

    @Test
    void staleAndMalformedButtonsAreAcknowledgedWithoutBookingOrLeakingData() {
        subscribe(202);
        var gift = lists.addText(owner, list, "Книга");
        var guest = lists.openGuest("Гость с сайта", null);
        lists.reserve(guest.token(), token, gift.id());
        callback(202, "book:" + gift.id());
        assertTrue(text(202).contains("уже забронировал"));
        callback(202, "book:not-an-id");
        assertTrue(lists.telegramReservations(friend, token).isEmpty());
        lists.changeExpiration(owner, list, java.time.LocalDate.now(clock));
        clock.advance(Duration.ofDays(1));
        callback(202, "view:" + list + ":0");
        assertTrue(text(202).contains("Срок доступа"));
        assertTrue(count("SELECT COUNT(*) FROM ws_telegram_outbox WHERE callback_query_id IS NOT NULL") >= 3);
    }

    @Test
    void twoConcurrentSubscribersCannotBothBookTheSameGift() throws Exception {
        subscribe(202);
        subscribe(303);
        var gift = lists.addText(owner, list, "Единственная книга");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> bot.onCallback(9001, 202, 202, true, "first", "book:" + gift.id()));
            var second = executor.submit(() -> bot.onCallback(9002, 303, 303, true, "second", "book:" + gift.id()));
            assertTrue(first.get(10, TimeUnit.SECONDS));
            assertTrue(second.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, lists.telegramReservations(friend, token).size() + lists.telegramReservations(another, token).size());
        assertEquals(1, count("SELECT COUNT(*) FROM ws_telegram_outbox WHERE chat_id=101"));
    }

    @Test
    void failureToQueueRegistrationReplyRollsBackAccountCreation() {
        message(404, "new_user", "/start");
        database.jdbc.execute("DROP TABLE ws_telegram_outbox");
        assertThrows(org.springframework.dao.DataAccessException.class, () -> message(404, "new_user", "new_user"));
        assertEquals(0, count("SELECT COUNT(*) FROM ws_account WHERE telegram_id=404"));
        assertEquals(1, count("SELECT COUNT(*) FROM ws_telegram_registration WHERE chat_id=404"));
    }

    @Test
    void persistedInlineButtonsReachDeliveryAdapterAndCallbackAcknowledgementGoesFirst() {
        lists.addText(owner, list, "Книга");
        subscribe(202);
        clearMessages();
        assertFalse(bot.onCallback(9000, 202, 101, true, "forged", "view:" + list + ":0"));
        callback(202, "view:" + list + ":0");
        var events = new java.util.ArrayList<String>();
        var buttons = new java.util.ArrayList<ru.wishlist.contract.TelegramMessenger.Button>();
        var messenger = new ru.wishlist.contract.TelegramMessenger() {
            public void sendText(long chat, String text) { events.add(text); }
            public void answerCallback(String id, String text) { events.add("ack:" + id); }
            public void sendInlineKeyboard(long chat, String text, List<List<Button>> keyboard) {
                events.add(text);
                keyboard.forEach(buttons::addAll);
            }
        };
        new TelegramOutbox(database, clock, messenger).drain();
        assertTrue(events.getFirst().startsWith("ack:"));
        assertEquals(1, events.stream().filter(event -> event.startsWith("ack:")).count());
        assertTrue(buttons.stream().anyMatch(button -> button.text().equals("Забронировать")));
        assertTrue(buttons.stream().filter(button -> button.callbackData() != null)
                .allMatch(button -> button.callbackData().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 64));
        assertEquals(0, count("SELECT COUNT(*) FROM ws_telegram_outbox"));
    }

    private UUID account(String login, long telegram) {
        UUID id = UUID.randomUUID();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id,telegram_username) VALUES (?,?,?,?,?)",
                id.toString(), login, login, telegram, login);
        return id;
    }

    private void subscribe(long chat) {
        message(chat, "test_user", "/start wl_" + token);
    }

    private void message(long chat, String username, String text) {
        assertTrue(bot.onMessage(++update, chat, chat, true, username, text));
    }

    private void callback(long chat, String data) {
        long id = ++update;
        assertTrue(bot.onCallback(id, chat, chat, true, "callback" + id, data));
        int count = count("SELECT COUNT(*) FROM ws_telegram_outbox");
        assertTrue(bot.onCallback(id, chat, chat, true, "callback" + id, data));
        assertEquals(count, count("SELECT COUNT(*) FROM ws_telegram_outbox"));
    }

    private String text(long chat) {
        return String.join("\n", database.jdbc.queryForList("SELECT message_text FROM ws_telegram_outbox WHERE chat_id=? ORDER BY sequence_id", String.class, chat));
    }

    private String keyboards(long chat) {
        return String.join("\n", database.jdbc.queryForList("SELECT inline_keyboard FROM ws_telegram_outbox WHERE chat_id=? AND inline_keyboard IS NOT NULL ORDER BY sequence_id", String.class, chat));
    }

    private void clearMessages() {
        database.jdbc.update("DELETE FROM ws_telegram_outbox");
    }

    private int count(String sql) {
        return database.jdbc.queryForObject(sql, Integer.class);
    }

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2030-01-10T12:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    }
}

package ru.wishlist.persistence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.WishlistService.CreateList;

import static org.junit.jupiter.api.Assertions.*;

class TelegramWishlistTest {
    private Database database;
    private JdbcWishlists wishlists;
    private TelegramWishlistBot bot;
    private TelegramOutbox delivery;
    private final MutableClock clock = new MutableClock();
    private final List<Message> messages = new ArrayList<>();
    private UUID owner;
    private UUID second;
    private long updateId;

    @BeforeEach
    void setup() {
        database = new Database(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        wishlists = new JdbcWishlists(database, clock);
        bot = new TelegramWishlistBot(database, clock);
        delivery = new TelegramOutbox(database, clock, (chat, text) -> messages.add(new Message(chat, text)));
        owner = account("alice", 1001);
        second = account("bob", 1002);
    }

    @Test
    void reservationNotifiesBothOwnersAndRetryingSameBookingDoesNotDuplicate() {
        var list = wishlists.create(owner, request("Праздник"));
        wishlists.acceptOwner(second, wishlists.inviteOwner(owner, list.id()).token());
        var item = wishlists.addText(owner, list.id(), "Книга");
        var guest = wishlists.openGuest("Секретное имя дарителя", null);
        String share = wishlists.share(owner, list.id());
        wishlists.reserve(guest.token(), share, item.id());
        wishlists.reserve(guest.token(), share, item.id());
        assertTrue(messages.isEmpty(), "Network delivery must happen after the reservation transaction");
        delivery.drain();
        assertEquals(2, messages.size());
        assertEquals(java.util.Set.of(1001L, 1002L), messages.stream().map(Message::chat).collect(java.util.stream.Collectors.toSet()));
        assertTrue(messages.stream().allMatch(message -> message.text().contains("Книга") && message.text().contains("Праздник")));
        assertTrue(messages.stream().noneMatch(message -> message.text().contains(guest.displayName())));
        delivery.drain();
        assertEquals(2, messages.size());
    }

    @Test
    void deliveryFailurePreservesBookingAndRetriesOnlyFailedRecipient() {
        var list = wishlists.create(owner, request("Праздник"));
        wishlists.acceptOwner(second, wishlists.inviteOwner(owner, list.id()).token());
        var item = wishlists.addText(owner, list.id(), "Книга");
        var guest = wishlists.openGuest("Гость", null);
        String share = wishlists.share(owner, list.id());
        wishlists.reserve(guest.token(), share, item.id());
        var failing = new TelegramOutbox(database, clock, (chat, text) -> {
            if (chat == 1001) throw new IllegalStateException("Offline");
            messages.add(new Message(chat, text));
        });
        failing.drain();
        assertEquals(1, messages.size());
        assertEquals(1002, messages.getFirst().chat());
        assertEquals(1, wishlists.myReservations(guest.token(), share).size());
        clock.advance(Duration.ofHours(2));
        new TelegramOutbox(database, clock, (chat, text) -> messages.add(new Message(chat, text))).drain();
        assertEquals(2, messages.size(), "A new dispatcher must recover the persisted failed notification");
        assertEquals(1001, messages.getLast().chat());
    }

    @Test
    void rejectedReservationDoesNotQueueMessages() {
        var list = wishlists.create(owner, request("Личный"));
        var item = wishlists.addText(owner, list.id(), "Книга");
        var guest = wishlists.openGuest("Владелец", owner);
        assertThrows(ru.wishlist.contract.DomainException.class,
                () -> wishlists.reserve(guest.token(), wishlists.share(owner, list.id()), item.id()));
        delivery.drain();
        assertTrue(messages.isEmpty());
    }

    @Test
    void commandsShowOwnAndCoownedListsButNeverAnotherUsersLists() {
        var own = wishlists.create(owner, request("Личный праздник"));
        wishlists.create(second, request("Чужой секретный список"));
        var shared = wishlists.create(second, request("Общий праздник"));
        wishlists.acceptOwner(owner, wishlists.inviteOwner(second, shared.id()).token());
        command(1001, "/wishlists");
        delivery.drain();
        assertTrue(last().contains("Личный праздник"));
        assertTrue(last().contains("Общий праздник"));
        assertFalse(last().contains("Чужой секретный список"));
        assertTrue(last().contains("/wish_1"));
    }

    @Test
    void listShowsReservedAndFreeItemsAndReflectsCancellation() {
        var list = wishlists.create(owner, request("Праздник"));
        var booked = wishlists.addText(owner, list.id(), "Выбранная книга");
        wishlists.addText(owner, list.id(), "Свободный билет");
        var guest = wishlists.openGuest("Гость", null);
        String share = wishlists.share(owner, list.id());
        wishlists.reserve(guest.token(), share, booked.id());
        delivery.drain();
        messages.clear();
        command(1001, "/wish_1");
        delivery.drain();
        assertTrue(last().contains("Забронировано: Выбранная книга"));
        assertTrue(last().contains("Свободно: Свободный билет"));
        wishlists.cancelReservation(guest.token(), share, booked.id());
        command(1001, "/wish_1");
        delivery.drain();
        assertTrue(last().contains("Свободно: Выбранная книга"));
    }

    @Test
    void unknownAccountCannotReadListsAndGroupMessagesAreIgnored() {
        wishlists.create(owner, request("Секретный список"));
        command(9009, "/wish_1");
        assertFalse(bot.onMessage(++updateId, 1001, -99, false, "/wishlists"));
        delivery.drain();
        assertEquals(1, messages.size());
        assertTrue(last().contains("имя пользователя в настройках Telegram"));
        assertFalse(last().contains("Секретный список"));
    }

    @Test
    void webhookRetriesDoNotDuplicateCommandReplies() {
        wishlists.create(owner, request("Праздник"));
        assertTrue(bot.onMessage(777, 1001, 1001, true, "/wishlists"));
        assertTrue(bot.onMessage(777, 1001, 1001, true, "/wishlists"));
        delivery.drain();
        assertEquals(1, messages.size());
    }

    @Test
    void commandRateLimitBoundsRepliesAndRecoversAfterOneMinute() {
        for (int i = 0; i < 25; i++) command(1001, "/help");
        delivery.drain();
        assertEquals(20, messages.size());
        clock.advance(Duration.ofMinutes(1));
        command(1001, "/wishlists");
        delivery.drain();
        assertEquals(21, messages.size());
    }

    @Test
    void archivedListsRemainVisibleToOwnersThroughTheBot() {
        wishlists.create(owner, new CreateList("Архивный праздник", null,
                java.time.LocalDate.parse("2030-01-11"), ZoneId.of("Europe/Moscow")));
        clock.advance(Duration.ofDays(2));
        command(1001, "/wishlists");
        delivery.drain();
        assertTrue(last().contains("Архивный праздник [архив]"));
        command(1001, "/wish_1");
        delivery.drain();
        assertTrue(last().contains("Архивный праздник [архив]"));
    }

    @Test
    void reservationAndNotificationAreCommittedAtomically() {
        var list = wishlists.create(owner, request("Праздник"));
        var gift = wishlists.addText(owner, list.id(), "Книга");
        var guest = wishlists.openGuest("Гость", null);
        String share = wishlists.share(owner, list.id());
        database.jdbc.execute("DROP TABLE ws_telegram_outbox");
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> wishlists.reserve(guest.token(), share, gift.id()));
        assertTrue(wishlists.myReservations(guest.token(), share).isEmpty());
        assertEquals(1, wishlists.sharedContents(share).textWishes().size());
    }

    @Test
    void twoConcurrentDispatchersDoNotClaimTheSamePendingMessage() throws Exception {
        var list = wishlists.create(owner, request("Праздник"));
        var guest = wishlists.openGuest("Гость", null);
        String share = wishlists.share(owner, list.id());
        for (int i = 0; i < 3; i++) {
            var item = wishlists.addText(owner, list.id(), "Подарок " + i);
            wishlists.reserve(guest.token(), share, item.id());
        }
        var sent = new java.util.concurrent.CopyOnWriteArrayList<String>();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> new TelegramOutbox(database, clock, (chat, text) -> sent.add(text)).drain());
            var second = executor.submit(() -> new TelegramOutbox(database, clock, (chat, text) -> sent.add(text)).drain());
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertEquals(3, sent.size());
        assertEquals(3, new java.util.HashSet<>(sent).size());
    }

    @Test
    void commandsPaginateLargeCollectionsAndLongItemsStayWithinTelegramLimit() {
        for (int i = 1; i <= 12; i++) wishlists.create(owner, request("Праздник " + i));
        command(1001, "/wishlists");
        delivery.drain();
        assertTrue(last().contains("/lists_2"));
        command(1001, "/lists_2");
        delivery.drain();
        assertTrue(last().contains("Праздник 12"));
        var list = wishlists.owned(owner, 0, 20).items().getFirst();
        for (int i = 0; i < 12; i++) wishlists.addText(owner, list.id(), "Ж".repeat(5000));
        command(1001, "/wish_1");
        delivery.drain();
        assertTrue(last().length() <= 4096);
        assertTrue(last().contains("/wish_1_2"));
        command(1001, "/wish_1_2");
        delivery.drain();
        assertTrue(last().contains("Страница 2"));
    }

    private UUID account(String login, long telegramId) {
        UUID id = UUID.randomUUID();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id) VALUES (?,?,?,?)",
                id.toString(), login, login, telegramId);
        return id;
    }

    private CreateList request(String title) {
        return new CreateList(title, null, null, ZoneId.of("Europe/Moscow"));
    }

    private void command(long chat, String text) {
        assertTrue(bot.onMessage(++updateId, chat, chat, true, text));
    }

    private String last() { return messages.getLast().text(); }
    private record Message(long chat, String text) {}

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2030-01-10T12:00:00Z");
        void advance(Duration duration) { now = now.plus(duration); }
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    }
}

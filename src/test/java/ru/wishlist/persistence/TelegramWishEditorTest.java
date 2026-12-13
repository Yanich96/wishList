package ru.wishlist.persistence;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import ru.wishlist.contract.TelegramMessenger;
import ru.wishlist.contract.WishlistService.CreateList;

import static org.junit.jupiter.api.Assertions.*;

class TelegramWishEditorTest {
    private Database database;
    private JdbcWishlists lists;
    private TelegramWishlistBot bot;
    private final MutableClock clock = new MutableClock();
    private UUID account;
    private UUID list;
    private long update;

    @BeforeEach
    void setup() {
        database = new Database(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        lists = new JdbcWishlists(database, clock);
        bot = new TelegramWishlistBot(database, clock);
        account = UUID.randomUUID();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id) VALUES (?,'alice','alice',1001)", account.toString());
        list = lists.create(account, new CreateList("Праздник", null, null, ZoneId.of("Europe/Moscow"))).id();
    }

    @Test
    void menuHasRealKeyboardAndTextWishIsSavedOnlyAfterConfirmation() {
        message("/start");
        assertTrue(keyboard().contains("Мои вишлисты"));
        select();
        message("Добавить желание");
        message("Билет на концерт");
        message("Без ссылки");
        message("Без цены");
        assertEquals(0, count());
        assertTrue(keyboard().contains("Сохранить желание"));
        message("Сохранить желание");
        assertEquals(1, count());
        assertEquals("Билет на концерт", lists.ownerContents(account, list).textWishes().getFirst().text());
        message("Список желаний");
        assertTrue(reply().contains("Свободно: Билет на концерт"));
    }

    @Test
    void productLinkAndCommaPriceUseSameMarketplaceCategoriesAsWebsite() {
        draft("Книга", "https://ozon.ru/product/123", "1500,50");
        message("Сохранить желание");
        var product = lists.ownerContents(account, list).marketplaceGroups()
                .get(ru.wishlist.contract.WishlistService.Marketplace.OZON).getFirst();
        assertEquals(new java.math.BigDecimal("1500.50"), product.price());
        assertEquals("https://ozon.ru/product/123", product.url().toString());
    }

    @Test
    void invalidValuesStayAtSameStepAndNeverInsertWish() {
        select();
        message("Добавить желание");
        message("x".repeat(161));
        assertEquals("DESCRIPTION", step());
        message("Книга");
        for (String bad : List.of("http://ozon.ru/1", "javascript:alert(1)", "https://user:pass@ozon.ru/1", "not a URL")) {
            message(bad);
            assertEquals("LINK", step());
        }
        message("Без ссылки");
        for (String bad : List.of("-1", "abc", "1.234", "10000000000")) {
            message(bad);
            assertEquals("PRICE", step());
        }
        assertEquals(0, count());
    }

    @Test
    void cancelAndSwitchingListDiscardDraftWithoutCreatingWish() {
        draft("Книга", "Без ссылки", "Без цены");
        message("Отмена");
        message("Сохранить желание");
        assertEquals(0, count());
        message("Добавить желание");
        message("Другое желание");
        message("Мои вишлисты");
        assertEquals("CHOOSING", step());
        assertNull(database.jdbc.queryForObject("SELECT description FROM ws_telegram_dialog WHERE chat_id=1001", String.class));
    }

    @Test
    void webhookRetryAndRepeatedSaveCannotDuplicateGiftEvenAfterRestart() {
        draft("Книга", "Без ссылки", "Без цены");
        long save = ++update;
        assertTrue(bot.onMessage(save, 1001, 1001, true, "Сохранить желание"));
        bot = new TelegramWishlistBot(database, clock);
        assertTrue(bot.onMessage(save, 1001, 1001, true, "Сохранить желание"));
        message("Сохранить желание");
        assertEquals(1, count());
    }

    @Test
    void draftPersistsAcrossBotInstancesAndExpiresAfterThirtyMinutes() {
        select();
        message("Добавить желание");
        message("Книга");
        bot = new TelegramWishlistBot(database, clock);
        message("Без ссылки");
        assertEquals("PRICE", step());
        clock.advance(Duration.ofMinutes(30));
        message("Без цены");
        assertTrue(reply().contains("истекло"));
        assertEquals(0, count());
    }

    @Test
    void ownAndCoownedChoicesExcludeOtherPeoplesListsAndUseStableIds() {
        UUID other = UUID.randomUUID();
        lists.create(other, new CreateList("Секретный", null, null, ZoneId.of("UTC")));
        var shared = lists.create(other, new CreateList("Общий", null, null, ZoneId.of("UTC")));
        lists.acceptOwner(account, lists.inviteOwner(other, shared.id()).token());
        message("Мои вишлисты");
        assertFalse(keyboard().contains("Секретный"));
        assertTrue(keyboard().contains("Общий"));
        // The stored choice still points to the same UUID after a title changes.
        database.jdbc.update("UPDATE ws_list SET title='Новое название' WHERE id=?", list.toString());
        message("1. Праздник");
        assertEquals(list.toString(), database.jdbc.queryForObject("SELECT list_id FROM ws_telegram_dialog WHERE chat_id=1001", String.class));
        assertTrue(reply().contains("Новое название"));
    }

    @Test
    void losingOwnershipOrArchivingDuringDraftPreventsSave() {
        draft("Книга", "Без ссылки", "Без цены");
        database.jdbc.update("DELETE FROM ws_owner WHERE list_id=? AND account_id=?", list.toString(), account.toString());
        message("Сохранить желание");
        assertEquals(0, count());
        assertTrue(reply().contains("недоступен"));
        database.jdbc.update("INSERT INTO ws_owner(list_id,account_id) VALUES (?,?)", list.toString(), account.toString());
        draft("Книга", "Без ссылки", "Без цены");
        database.jdbc.update("UPDATE ws_list SET expires_on=? WHERE id=?", LocalDate.parse("2029-12-31"), list.toString());
        message("Сохранить желание");
        assertEquals(0, count());
        assertTrue(reply().contains("архиве"));
    }

    @Test
    void unknownUserAndGroupCannotStartEditorOrReadTitles() {
        assertTrue(bot.onMessage(++update, 9009, 9009, true, "Мои вишлисты"));
        assertFalse(reply().contains("Праздник"));
        assertFalse(bot.onMessage(++update, 1001, -100, false, "Мои вишлисты"));
        assertEquals(0, database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_dialog", Integer.class));
    }

    @Test
    void coownerCanAddToSharedListAndArchivedListOnlyAllowsViewing() {
        UUID other = UUID.randomUUID();
        var shared = lists.create(other, new CreateList("Общий", null, null, ZoneId.of("UTC")));
        lists.acceptOwner(account, lists.inviteOwner(other, shared.id()).token());
        message("Мои вишлисты");
        message("2. Общий");
        message("Добавить желание");
        message("Общий подарок");
        message("Без ссылки");
        message("Без цены");
        message("Сохранить желание");
        assertEquals(1, lists.ownerContents(other, shared.id()).textWishes().size());
        database.jdbc.update("UPDATE ws_list SET expires_on=? WHERE id=?", LocalDate.parse("2029-12-31"), shared.id().toString());
        message("Список желаний");
        assertTrue(reply().contains("Общий подарок"));
        assertFalse(keyboard().contains("Добавить желание"));
        message("Добавить желание");
        assertTrue(reply().contains("архиве"));
        assertEquals(1, count());
    }

    @Test
    void failedReplyStorageRollsBackSavedWishAndDeduplicationTogether() {
        draft("Книга", "Без ссылки", "Без цены");
        database.jdbc.execute("DROP TABLE ws_telegram_outbox");
        long save = ++update;
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> bot.onMessage(save, 1001, 1001, true, "Сохранить желание"));
        assertEquals(0, count());
        assertEquals("CONFIRM", step());
        assertEquals(0, database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_update WHERE update_id=?", Integer.class, save));
    }

    @Test
    void listAndWishButtonsPaginateAndDeliveryRetainsKeyboardAfterWorkerRestart() {
        for (int i = 0; i < 9; i++) lists.create(account, new CreateList("Повод " + i, null, null, ZoneId.of("UTC")));
        message("Мои вишлисты");
        assertTrue(keyboard().contains("Ещё списки →"));
        message("Ещё списки →");
        assertTrue(keyboard().contains("← Предыдущие списки"));
        message("← Предыдущие списки");
        message("1. Праздник");
        for (int i = 0; i < 9; i++) lists.addText(account, list, "Подарок " + i);
        message("Список желаний");
        assertTrue(keyboard().contains("Ещё желания →"));
        message("Ещё желания →");
        assertTrue(reply().contains("Подарок 8"));
        var keyboards = new ArrayList<List<List<String>>>();
        TelegramMessenger messenger = new TelegramMessenger() {
            public void sendText(long chat, String text) { fail("Bot messages must include their stored keyboard"); }
            public void sendKeyboard(long chat, String text, List<List<String>> keyboard) { keyboards.add(keyboard); }
        };
        new TelegramOutbox(database, clock, messenger).drain();
        assertFalse(keyboards.isEmpty());
        assertTrue(keyboards.getLast().stream().flatMap(List::stream).anyMatch("Мои вишлисты"::equals));
    }

    private void select() { message("Мои вишлисты"); message("1. Праздник"); }
    private void draft(String title, String url, String price) {
        select(); message("Добавить желание"); message(title); message(url); message(price);
    }
    private void message(String text) { assertTrue(bot.onMessage(++update, 1001, 1001, true, text)); }
    private int count() { return database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish", Integer.class); }
    private String step() { return database.jdbc.queryForObject("SELECT step FROM ws_telegram_dialog WHERE chat_id=1001", String.class); }
    private String reply() { return database.jdbc.queryForObject("SELECT message_text FROM ws_telegram_outbox ORDER BY sequence_id DESC LIMIT 1", String.class); }
    private String keyboard() { return database.jdbc.queryForObject("SELECT reply_keyboard FROM ws_telegram_outbox ORDER BY sequence_id DESC LIMIT 1", String.class); }

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2030-01-10T12:00:00Z");
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { return this; }
        public Instant instant() { return now; }
        void advance(Duration duration) { now = now.plus(duration); }
    }
}

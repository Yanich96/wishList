package ru.wishlist.persistence;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.UUID;
import java.util.function.Supplier;

import ru.wishlist.contract.DomainException;

/** Owner commands and a persistent wish editor in the verified private Telegram chat. */
public final class TelegramWishlistBot {
    private static final int LIST_PAGE_SIZE = 10;
    private static final int ITEM_PAGE_SIZE = 8;
    private static final Pattern LISTS = Pattern.compile("/lists_([1-9][0-9]{0,6})");
    private static final Pattern WISH = Pattern.compile("/wish_([1-9][0-9]{0,6})(?:_([1-9][0-9]{0,6}))?");
    private final Database database;
    private final Clock clock;
    private final TelegramCommunity community;
    private final TelegramListManager listManager;

    public TelegramWishlistBot(Database database, Clock clock) {
        this(database, clock, "wishlist_tests_bot");
    }

    public TelegramWishlistBot(Database database, Clock clock, String botUsername) {
        this.database = database;
        this.clock = clock;
        this.community = new TelegramCommunity(database, clock, botUsername);
        this.listManager = new TelegramListManager(database, clock, botUsername);
    }

    public boolean onMessage(long updateId, long userId, long chatId, boolean privateChat, String text) {
        return onMessage(updateId, userId, chatId, privateChat, null, text);
    }

    public boolean onMessage(long updateId, long userId, long chatId, boolean privateChat, String username, String text) {
        if (!privateChat || userId <= 0 || userId != chatId || text == null || text.length() > 4096) {
            return false;
        }
        return update(updateId, chatId, null, () -> {
            var accounts = database.jdbc.query("SELECT id FROM ws_account WHERE telegram_id=?",
                    (rs, number) -> rs.getString("id"), userId);
            String account = accounts.isEmpty() ? null : accounts.getFirst();
            if (listManager.message(account, chatId, text.strip())) return true;
            if (community.message(account, chatId, username, text.strip())) return true;
            if (!accounts.isEmpty() && new TelegramWishEditor(database, clock).handle(accounts.getFirst(), chatId, text.strip())) {
                return true;
            }
            String reply = accounts.isEmpty()
                    ? "Сначала войдите на сайт Wishlist через Telegram. После подтверждения кода здесь будут доступны ваши списки: /wishlists"
                    : reply(accounts.getFirst(), text.strip().split("\\s+", 2)[0]);
            TelegramOutbox.enqueue(database, clock, chatId, reply, TelegramWishEditor.HOME);
            return true;
        });
    }

    public boolean onCallback(long updateId, long userId, long chatId, boolean privateChat, String callbackId, String data) {
        if (!privateChat || userId <= 0 || userId != chatId || callbackId == null || callbackId.isBlank()
                || callbackId.length() > 256 || data == null || data.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 64) {
            return false;
        }
        return update(updateId, chatId, callbackId, () -> {
            var accounts = database.jdbc.queryForList("SELECT id FROM ws_account WHERE telegram_id=?", String.class, userId);
            String account = accounts.isEmpty() ? null : accounts.getFirst();
            if (!listManager.callback(account, chatId, data)) community.callback(account, chatId, data);
            return true;
        });
    }

    public String shareLink(UUID account, UUID list) {
        return community.shareLink(account, list);
    }

    private boolean update(long updateId, long chatId, String callbackId, Supplier<Boolean> action) {
        try {
            return database.bot(() -> {
                if (seen(updateId)) return true;
                database.jdbc.update("INSERT INTO ws_telegram_update(update_id) VALUES (?)", updateId);
                if (callbackId != null) TelegramOutbox.callback(database, clock, chatId, callbackId);
                if (!withinRateLimit(chatId)) return true;
                return action.get();
            });
        } catch (DomainException exception) {
            // The failed transaction has rolled back before recording the user-facing error.
            return database.bot(() -> {
                if (seen(updateId)) return true;
                database.jdbc.update("INSERT INTO ws_telegram_update(update_id) VALUES (?)", updateId);
                if (callbackId != null) TelegramOutbox.callback(database, clock, chatId, callbackId);
                String text = switch (exception.code()) {
                    case RESERVATION_LIMIT -> "Можно забронировать до 3 подарков на один вишлист. Сначала отмените одну из своих броней.";
                    case ALREADY_RESERVED -> "Этот подарок уже забронировал другой человек. Обновите список и выберите другой.";
                    case OWN_LIST -> "Нельзя бронировать подарки из собственного вишлиста.";
                    case EXPIRED, ARCHIVED -> "Срок доступа к списку или срок действия приглашения закончился. Откройте актуальную ссылку.";
                    case OWNER_LIMIT -> "У списка уже два владельца. Добавить третьего нельзя.";
                    case SELF_INVITATION -> "Вы уже владелец этого списка. Не нужно принимать своё приглашение.";
                    case ALREADY_USED -> "Это приглашение уже использовано. Попросите владельца создать новое.";
                    case RESERVED_ITEM -> "У вас есть бронь в этом списке. Отмените её перед принятием приглашения владельца.";
                    case FORBIDDEN, NOT_FOUND -> "Список или подарок недоступен. Откройте ссылку, которую отправил владелец.";
                    default -> "Кнопка устарела или команда не распознана. Откройте список заново.";
                };
                TelegramOutbox.enqueue(database, clock, chatId, text, TelegramWishEditor.HOME);
                return true;
            });
        }
    }

    private boolean seen(long updateId) {
        return database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_update WHERE update_id=?",
                Integer.class, updateId) > 0;
    }

    private String reply(String account, String command) {
        // Telegram may append @bot_username to commands. Identity comes from numeric sender ID.
        command = command.split("@", 2)[0];
        if (command.equals("/wishlists") || command.equals("/wishlist")) return lists(account, 1);
        Matcher pages = LISTS.matcher(command);
        if (pages.matches()) return lists(account, Integer.parseInt(pages.group(1)));
        Matcher wish = WISH.matcher(command);
        if (wish.matches()) {
            return contents(account, Integer.parseInt(wish.group(1)),
                    wish.group(2) == null ? 1 : Integer.parseInt(wish.group(2)));
        }
        return "Тёплые желания\n\n/wishlists — ваши личные и совместные вишлисты.\n"
                + "Нажмите команду /wish_… рядом со списком, чтобы посмотреть подарки.\n"
                + "В каждом списке видны свободные и забронированные позиции.\n"
                + "Нажмите «Мои вишлисты», выберите список и «Добавить желание», чтобы заполнить его прямо здесь.\n"
                + "/cancel — отменить добавление.\n/help — эта подсказка.";
    }

    private String lists(String account, int page) {
        long total = database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_owner WHERE account_id=?",
                Long.class, account);
        long offset = (long) (page - 1) * LIST_PAGE_SIZE;
        if (total == 0) return "У вас пока нет вишлистов. Создайте первый на сайте Wishlist.";
        if (offset >= total) return "Такой страницы нет. Вернуться к спискам: /wishlists";
        var rows = database.jdbc.query("""
                SELECT l.id,l.title,l.expires_on,l.zone_id FROM ws_list l
                JOIN ws_owner o ON o.list_id=l.id WHERE o.account_id=?
                ORDER BY l.sequence_id LIMIT ? OFFSET ?
                """, (rs, number) -> new OwnedList(rs.getString("id"), rs.getString("title"),
                rs.getObject("expires_on", LocalDate.class), ZoneId.of(rs.getString("zone_id"))),
                account, LIST_PAGE_SIZE, offset);
        StringBuilder text = new StringBuilder("Ваши вишлисты · Страница " + page + "\n");
        for (int index = 0; index < rows.size(); index++) {
            OwnedList list = rows.get(index);
            text.append("\n").append(offset + index + 1).append(". ").append(list.title());
            if (archived(list)) text.append(" [архив]");
            text.append("\n/wish_").append(offset + index + 1).append("\n");
        }
        if (page > 1) text.append("\n← /lists_").append(page - 1);
        if (offset + LIST_PAGE_SIZE < total) text.append("\nДальше → /lists_").append(page + 1);
        return text.toString();
    }

    private String contents(String account, int listNumber, int page) {
        var lists = database.jdbc.query("""
                SELECT l.id,l.title,l.expires_on,l.zone_id FROM ws_list l
                JOIN ws_owner o ON o.list_id=l.id WHERE o.account_id=?
                ORDER BY l.sequence_id LIMIT 1 OFFSET ?
                """, (rs, number) -> new OwnedList(rs.getString("id"), rs.getString("title"),
                rs.getObject("expires_on", LocalDate.class), ZoneId.of(rs.getString("zone_id"))),
                account, listNumber - 1);
        if (lists.isEmpty()) return "Список не найден среди ваших вишлистов. Обновите перечень: /wishlists";
        OwnedList list = lists.getFirst();
        long total = database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish WHERE list_id=?", Long.class, list.id());
        long booked = database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish WHERE list_id=? AND guest_hash IS NOT NULL",
                Long.class, list.id());
        long offset = (long) (page - 1) * ITEM_PAGE_SIZE;
        if (offset >= total && page > 1) return "Такой страницы нет. Открыть список: /wish_" + listNumber;
        StringBuilder text = new StringBuilder(list.title());
        if (archived(list)) text.append(" [архив]");
        text.append("\nЗабронировано: ").append(booked).append(" из ").append(total)
                .append(" · Свободно: ").append(total - booked).append("\nСтраница ").append(page).append("\n");
        var items = database.jdbc.queryForList("""
                SELECT description,guest_hash,price,marketplace FROM ws_wish
                WHERE list_id=? ORDER BY sequence_id LIMIT ? OFFSET ?
                """, list.id(), ITEM_PAGE_SIZE, offset);
        if (items.isEmpty()) text.append("\nПока нет пожеланий. Добавьте их на сайте.");
        for (var item : items) {
            text.append("\n").append(item.get("guest_hash") == null ? "Свободно: " : "Забронировано: ")
                    .append(TelegramOutbox.shorten((String) item.get("description"), 230));
            if (item.get("price") != null) text.append(" · ").append(item.get("price")).append(" ₽");
            if (item.get("marketplace") != null) text.append(" · ").append(item.get("marketplace"));
            text.append("\n");
        }
        if (page > 1) text.append("\n← /wish_").append(listNumber).append("_").append(page - 1);
        if (offset + ITEM_PAGE_SIZE < total) text.append("\nДальше → /wish_").append(listNumber).append("_").append(page + 1);
        return text.append("\nВсе списки: /wishlists").toString();
    }

    private boolean archived(OwnedList list) {
        return list.expires() != null && !clock.instant().isBefore(
                list.expires().plusDays(1).atStartOfDay(list.zone()).toInstant());
    }

    private boolean withinRateLimit(long chatId) {
        var rates = database.jdbc.queryForList("SELECT window_started,command_count FROM ws_telegram_command_rate WHERE chat_id=?", chatId);
        if (rates.isEmpty()) {
            database.jdbc.update("INSERT INTO ws_telegram_command_rate(chat_id,window_started,command_count) VALUES (?,?,1)",
                    chatId, clock.millis());
            return true;
        }
        var rate = rates.getFirst();
        if (clock.millis() - ((Number) rate.get("window_started")).longValue() >= 60_000) {
            database.jdbc.update("UPDATE ws_telegram_command_rate SET window_started=?,command_count=1 WHERE chat_id=?",
                    clock.millis(), chatId);
            return true;
        }
        if (((Number) rate.get("command_count")).intValue() >= 20) return false;
        database.jdbc.update("UPDATE ws_telegram_command_rate SET command_count=command_count+1 WHERE chat_id=?", chatId);
        return true;
    }

    private record OwnedList(String id, String title, LocalDate expires, ZoneId zone) {}
}

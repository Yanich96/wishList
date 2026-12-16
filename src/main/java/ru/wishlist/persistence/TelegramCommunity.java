package ru.wishlist.persistence;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.TelegramMessenger.Button;
import ru.wishlist.contract.WishlistService.ReservedWish;

import static ru.wishlist.contract.DomainException.Code.*;

/** Registration, shared-list bookmarks and gift buttons in a verified private chat. */
final class TelegramCommunity {
    static final String FRIENDS = "Списки пожеланий друзей";
    static final String SHARE = "Поделиться в Telegram";
    private static final int PAGE_SIZE = 5;
    private final Database database;
    private final Clock clock;
    private final JdbcWishlists lists;
    private final String botUsername;

    TelegramCommunity(Database database, Clock clock, String botUsername) {
        this.database = database;
        this.clock = clock;
        this.botUsername = botUsername;
        this.lists = new JdbcWishlists(database, clock);
    }

    boolean message(String account, long chat, String username, String text) {
        String sharedToken = text.startsWith("/start wl_") ? text.substring(10).strip() : null;
        if (account == null) {
            register(chat, username, text, sharedToken);
            return true;
        }
        if (sharedToken != null) {
            clearEditor(chat);
            subscribe(account, sharedToken);
            home(chat, "Список сохранён в «Списках пожеланий друзей».");
            show(UUID.fromString(account), chat, sharedList(account, sharedToken).toString(), 0, false);
            return true;
        }
        if (FRIENDS.equals(text)) {
            clearEditor(chat);
            friends(account, chat, 0);
            return true;
        }
        if (SHARE.equals(text)) {
            var selected = database.jdbc.queryForList(
                    "SELECT list_id FROM ws_telegram_dialog WHERE chat_id=? AND step='SELECTED' AND expires_at>?",
                    String.class, chat, clock.millis());
            if (selected.isEmpty()) {
                home(chat, "Сначала нажмите «Мои вишлисты» и выберите список.");
            } else {
                UUID id = UUID.fromString(selected.getFirst());
                String title = lists.readAsOwner(UUID.fromString(account), id).title();
                String link = shareLink(UUID.fromString(account), id);
                String chooser = "https://t.me/share/url?url=" + encode(link) + "&text=" + encode("Мой вишлист «" + title + "»");
                TelegramOutbox.inline(database, clock, chat,
                        "Отправьте ссылку другу или перешлите это сообщение:\n" + link
                                + "\nПолучатель откроет список в боте и сможет забронировать подарок.",
                        List.of(List.of(Button.link("Отправить другу", chooser))));
            }
            return true;
        }
        return false;
    }

    String shareLink(UUID account, UUID list) {
        if (!botUsername.matches("[A-Za-z0-9_]{5,32}")) throw new DomainException(VALIDATION);
        return "https://t.me/" + botUsername + "?start=wl_" + lists.share(account, list);
    }

    void callback(String account, long chat, String data) {
        if (account == null) {
            home(chat, "Сначала откройте бота командой /start и зарегистрируйтесь.");
            return;
        }
        String[] parts = data.split(":", -1);
        if (parts.length == 2 && parts[0].equals("friends")) {
            friends(account, chat, page(parts[1]));
            return;
        }
        if (parts.length == 3 && (parts[0].equals("view") || parts[0].equals("mine"))) {
            show(UUID.fromString(account), chat, uuid(parts[1]).toString(), page(parts[2]), parts[0].equals("mine"));
            return;
        }
        if (parts.length == 2 && (parts[0].equals("book") || parts[0].equals("cancel"))) {
            UUID item = uuid(parts[1]);
            var rows = database.jdbc.queryForList("SELECT list_id FROM ws_wish WHERE id=?", String.class, item.toString());
            if (rows.isEmpty()) throw new DomainException(NOT_FOUND);
            String list = rows.getFirst();
            String token = subscription(account, list);
            if (parts[0].equals("book")) {
                lists.reserveFromTelegram(UUID.fromString(account), token, item);
                home(chat, "Подарок забронирован. Владелец получит уведомление. Управление — в «Моих бронях» этого списка.");
            } else {
                lists.cancelFromTelegram(UUID.fromString(account), token, item);
                home(chat, "Бронь отменена. Подарок снова доступен другим.");
            }
            show(UUID.fromString(account), chat, list, 0, parts[0].equals("cancel"));
            return;
        }
        throw new DomainException(VALIDATION);
    }

    private void register(long chat, String username, String text, String sharedToken) {
        if (username == null || !username.matches("[A-Za-z0-9_]{3,32}")) {
            home(chat, "Чтобы потом входить на сайт, задайте имя пользователя в настройках Telegram (например, @username), затем отправьте /start ещё раз.");
            if (sharedToken != null) pending(chat, sharedToken);
            return;
        }
        if (text.equals("/cancel") || text.equals("Отмена")) {
            database.jdbc.update("DELETE FROM ws_telegram_registration WHERE chat_id=?", chat);
            database.jdbc.update("DELETE FROM ws_telegram_owner_offer WHERE chat_id=?", chat);
            home(chat, "Регистрация отменена. Чтобы начать снова, отправьте /start.");
            return;
        }
        var rows = database.jdbc.query("SELECT pending_share_token,expires_at FROM ws_telegram_registration WHERE chat_id=?",
                (rs, index) -> new Pending(rs.getString("pending_share_token"), rs.getLong("expires_at")), chat);
        Pending previous = rows.isEmpty() ? null : rows.getFirst();
        if (text.startsWith("/") || previous == null || previous.expires() <= clock.millis()) {
            String token = sharedToken != null ? sharedToken
                    : previous != null && previous.expires() > clock.millis() ? previous.token() : null;
            pending(chat, token);
            home(chat, "Давайте зарегистрируемся. Придумайте логин для сайта: 3–40 символов, первая — латинская буква, далее буквы, цифры, _, . или -. Например: yana_62. Отмена — /cancel.");
            return;
        }
        if (!text.matches("[A-Za-z][A-Za-z0-9_.-]{2,39}")) {
            home(chat, "Логин должен содержать 3–40 символов и начинаться с латинской буквы. Например: yana_62. Попробуйте другой.");
            return;
        }
        String key = text.toLowerCase(Locale.ROOT);
        if (database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_account WHERE login_key=?", Integer.class, key) != 0) {
            home(chat, "Этот логин уже занят. Придумайте другой логин.");
            return;
        }
        // Numeric sender ID is authoritative. Recycled usernames never grant access to another account.
        String normalized = username.toLowerCase(Locale.ROOT);
        database.jdbc.update("UPDATE ws_account SET telegram_username=NULL WHERE LOWER(TRIM(telegram_username)) IN (?,?) AND telegram_id<>?",
                normalized, "@" + normalized, chat);
        String account = UUID.randomUUID().toString();
        database.jdbc.update("INSERT INTO ws_account(id,login,login_key,telegram_id,telegram_username) VALUES (?,?,?,?,?)",
                account, text, key, chat, normalized);
        database.jdbc.update("DELETE FROM ws_telegram_registration WHERE chat_id=?", chat);
        home(chat, "Готово! Ваш логин: " + text + ". Telegram: @" + normalized
                + ".\nНа сайте укажите эту пару и подтвердите вход кодом из бота.");
        new TelegramListManager(database, clock, botUsername).afterRegistration(chat);
        if (previous.token() != null) {
            // Expired links should not roll back an otherwise successful registration.
            var active = database.jdbc.queryForList("SELECT id FROM ws_list WHERE share_token=?", String.class, previous.token());
            if (!active.isEmpty()) {
                rememberSubscription(account, active.getFirst(), previous.token());
                home(chat, "Приглашённый вишлист сохранён. Нажмите «Списки пожеланий друзей». Если срок списка закончился, бронирование будет недоступно.");
            }
        }
    }

    private void pending(long chat, String token) {
        database.jdbc.update("DELETE FROM ws_telegram_registration WHERE chat_id=?", chat);
        database.jdbc.update("INSERT INTO ws_telegram_registration(chat_id,pending_share_token,expires_at) VALUES (?,?,?)",
                chat, token != null && token.matches("[A-Za-z0-9_-]{43}") ? token : null, clock.millis() + 1_800_000);
    }

    private void subscribe(String account, String token) {
        UUID list = sharedList(account, token);
        rememberSubscription(account, list.toString(), token);
    }

    private UUID sharedList(String account, String token) {
        if (!token.matches("[A-Za-z0-9_-]{43}")) throw new DomainException(NOT_FOUND);
        return lists.readShared(token).id();
    }

    private void rememberSubscription(String account, String list, String token) {
        if (database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_subscription WHERE account_id=? AND list_id=?",
                Integer.class, account, list) == 0) {
            database.jdbc.update("INSERT INTO ws_telegram_subscription(account_id,list_id,share_token) VALUES (?,?,?)",
                    account, list, token);
        } else {
            database.jdbc.update("UPDATE ws_telegram_subscription SET share_token=? WHERE account_id=? AND list_id=?", token, account, list);
        }
    }

    private void friends(String account, long chat, int page) {
        var rows = database.jdbc.queryForList("""
                SELECT l.id,l.title FROM ws_telegram_subscription s JOIN ws_list l ON l.id=s.list_id
                WHERE s.account_id=? ORDER BY s.sequence_id LIMIT ? OFFSET ?
                """, account, PAGE_SIZE + 1, (long) page * PAGE_SIZE);
        var buttons = new ArrayList<List<Button>>();
        for (var row : rows.subList(0, Math.min(PAGE_SIZE, rows.size()))) {
            String list = (String) row.get("id");
            buttons.add(List.of(Button.action(TelegramOutbox.shorten((String) row.get("title"), 60), "view:" + list + ":0")));
        }
        navigation(buttons, "friends:", page, rows.size() > PAGE_SIZE);
        home(chat, "Списки пожеланий друзей");
        TelegramOutbox.inline(database, clock, chat,
                rows.isEmpty() ? "Пока здесь нет списков. Попросите друга отправить ссылку на его вишлист в этом боте."
                        : "Полученные вишлисты · Страница " + (page + 1) + ". Выберите список:", buttons);
    }

    private void show(UUID account, long chat, String id, int page, boolean mine) {
        String token = subscription(account.toString(), id);
        var list = lists.readShared(token);
        var wishes = new ArrayList<ReservedWish>();
        if (mine) {
            wishes.addAll(lists.telegramReservations(account, token));
        } else {
            // Query only free wishes: booked descriptions and links never appear to another subscriber.
            wishes.addAll(database.jdbc.query("""
                    SELECT id,description,url,price FROM ws_wish
                    WHERE list_id=? AND guest_hash IS NULL ORDER BY sequence_id LIMIT ? OFFSET ?
                    """, (rs, index) -> new ReservedWish(UUID.fromString(rs.getString("id")), list.id(),
                    rs.getString("description"), rs.getString("url") == null ? null : java.net.URI.create(rs.getString("url")),
                    rs.getBigDecimal("price")), id, PAGE_SIZE + 1, (long) page * PAGE_SIZE));
        }
        String owners = String.join(", ", database.jdbc.queryForList("""
                SELECT a.login FROM ws_owner o JOIN ws_account a ON a.id=o.account_id
                WHERE o.list_id=? ORDER BY a.login_key
                """, String.class, id));
        boolean owner = database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_owner WHERE list_id=? AND account_id=?",
                Integer.class, id, account.toString()) > 0;
        var heading = new StringBuilder(list.title()).append("\nВладелец: ").append(owners)
                .append(mine ? "\nМои брони (до 3 на список)" : "\nДоступные подарки · Страница " + (page + 1));
        var buttons = new ArrayList<List<Button>>();
        if (wishes.isEmpty()) heading.append(mine ? "\nУ вас пока нет броней." : "\nНа этой странице нет свободных подарков.");
        TelegramOutbox.enqueue(database, clock, chat, heading.toString());
        for (var wish : wishes.subList(0, Math.min(PAGE_SIZE, wishes.size()))) {
            String text = TelegramOutbox.shorten(wish.description(), 1200)
                    + (wish.price() == null ? "\nЦена не указана" : "\n" + wish.price() + " ₽")
                    + (wish.url() == null ? "" : "\n" + wish.url());
            var giftButtons = new ArrayList<List<Button>>();
            if (!owner) giftButtons.add(List.of(Button.action(mine ? "Отменить бронь" : "Забронировать",
                    (mine ? "cancel:" : "book:") + wish.id())));
            TelegramOutbox.inline(database, clock, chat, text, giftButtons);
        }
        if (!mine) navigation(buttons, "view:" + id + ":", page, wishes.size() > PAGE_SIZE);
        buttons.add(List.of(Button.action(mine ? "Доступные подарки" : "Мои брони", (mine ? "view:" : "mine:") + id + ":0")));
        buttons.add(List.of(Button.action("К спискам друзей", "friends:0")));
        TelegramOutbox.inline(database, clock, chat, "Что хотите сделать дальше?", buttons);
    }

    private String subscription(String account, String list) {
        var rows = database.jdbc.queryForList("SELECT share_token FROM ws_telegram_subscription WHERE account_id=? AND list_id=?",
                String.class, account, list);
        if (rows.isEmpty()) throw new DomainException(FORBIDDEN);
        return rows.getFirst();
    }

    private void navigation(List<List<Button>> buttons, String prefix, int page, boolean more) {
        var row = new ArrayList<Button>();
        if (page > 0) row.add(Button.action("← Назад", prefix + (page - 1)));
        if (more) row.add(Button.action("Дальше →", prefix + (page + 1)));
        if (!row.isEmpty()) buttons.add(row);
    }

    private void home(long chat, String text) {
        TelegramOutbox.enqueue(database, clock, chat, text, TelegramWishEditor.HOME);
    }

    private void clearEditor(long chat) {
        database.jdbc.update("DELETE FROM ws_telegram_dialog WHERE chat_id=?", chat);
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static int page(String value) {
        if (!value.matches("[0-9]{1,6}")) throw new DomainException(VALIDATION);
        return Integer.parseInt(value);
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException exception) {
            throw new DomainException(VALIDATION);
        }
    }

    private record Pending(String token, long expires) {}
}

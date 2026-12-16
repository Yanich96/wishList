package ru.wishlist.persistence;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.List;
import java.util.UUID;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.TelegramMessenger.Button;
import ru.wishlist.contract.WishlistService.CreateList;

import static ru.wishlist.contract.DomainException.Code.*;

/** Persistent create-list and coowner dialogs, inside the bot's atomic transaction. */
final class TelegramListManager {
    static final String NEW = "Новый список желаний";
    static final String INVITE = "Добавить владельца";
    private static final String SAVE = "Создать вишлист";
    private static final String FRIEND_YES = "Да, добавить в друзья";
    private static final String FRIEND_NO = "Нет, только совладелец";
    private static final long LIFETIME = 1_800_000;
    private final Database database;
    private final Clock clock;
    private final JdbcWishlists lists;
    private final String botUsername;

    TelegramListManager(Database database, Clock clock, String botUsername) {
        this.database = database;
        this.clock = clock;
        this.botUsername = botUsername;
        lists = new JdbcWishlists(database, clock);
    }

    boolean message(String account, long chat, String text) {
        if (text.startsWith("/start ow_")) {
            String token = text.substring(10).strip();
            if (!token.matches("[A-Za-z0-9_-]{43}")) throw new DomainException(NOT_FOUND);
            database.jdbc.update("DELETE FROM ws_telegram_owner_offer WHERE chat_id=?", chat);
            database.jdbc.update("INSERT INTO ws_telegram_owner_offer(chat_id,invitation_token,expires_at) VALUES (?,?,?)",
                    chat, token, clock.millis() + LIFETIME);
            clear(chat);
            clearEditor(chat);
            if (account == null) return false; // Registration keeps the invitation for this chat.
            offer(account, chat, token);
            return true;
        }
        if (account == null) return false;
        if (NEW.equals(text)) {
            clear(chat);
            clearEditor(chat);
            database.jdbc.update("INSERT INTO ws_telegram_list_dialog(chat_id,account_id,step,expires_at) VALUES (?,?,'TITLE',?)",
                    chat, account, clock.millis() + LIFETIME);
            say(chat, "Как назвать вишлист? Введите название от 1 до 120 символов.", keyboard());
            return true;
        }
        if (INVITE.equals(text)) {
            var selected = database.jdbc.queryForList("""
                    SELECT list_id FROM ws_telegram_dialog
                    WHERE chat_id=? AND step='SELECTED' AND expires_at>?
                    """, String.class, chat, clock.millis());
            if (selected.isEmpty()) {
                say(chat, "Сначала выберите свой список через «Мои вишлисты».", TelegramWishEditor.HOME);
                return true;
            }
            var list = lists.readAsOwner(UUID.fromString(account), UUID.fromString(selected.getFirst()));
            if (list.state() == ru.wishlist.contract.WishlistService.State.ARCHIVED) throw new DomainException(EXPIRED);
            if (list.owners().size() >= 2) throw new DomainException(OWNER_LIMIT);
            clear(chat);
            database.jdbc.update("""
                    INSERT INTO ws_telegram_list_dialog(chat_id,account_id,step,list_id,expires_at)
                    VALUES (?,?,'OWNER_FRIEND',?,?)
                    """, chat, account, list.id().toString(), clock.millis() + LIFETIME);
            say(chat, "Добавить будущего совладельца также в друзья после принятия приглашения?",
                    List.of(List.of(FRIEND_YES), List.of(FRIEND_NO), List.of("Отмена")));
            return true;
        }
        Dialog dialog = dialog(chat);
        if (dialog == null) return false;
        if (text.equals(TelegramWishEditor.MENU) || text.equals(TelegramCommunity.FRIENDS) || text.startsWith("/start")) {
            clear(chat);
            return false;
        }
        if (!account.equals(dialog.account()) || clock.millis() >= dialog.expires()) {
            clear(chat);
            say(chat, "Время диалога истекло. Начните создание списка или приглашения заново.", TelegramWishEditor.HOME);
            return true;
        }
        if (text.equals("Отмена") || text.equals("/cancel")) {
            clear(chat);
            say(chat, "Действие отменено. Новый список и приглашение не созданы.", TelegramWishEditor.HOME);
            return true;
        }
        if (text.startsWith("/")) return false;
        switch (dialog.step()) {
            case "TITLE" -> {
                if (text.isBlank() || text.length() > 120) {
                    say(chat, "Введите название от 1 до 120 символов.", keyboard());
                    return true;
                }
                database.jdbc.update("UPDATE ws_telegram_list_dialog SET title=? WHERE chat_id=?", text, chat);
                step(chat, "OCCASION");
                say(chat, "Когда праздник? Введите дату ДД.ММ.ГГГГ (например, 25.12.2030) или ГГГГ-ММ-ДД. Дату можно не указывать.", keyboard("Без даты"));
            }
            case "OCCASION" -> {
                LocalDate occasion;
                try {
                    occasion = text.equals("Без даты") ? null : date(text);
                } catch (DateTimeException failure) {
                    say(chat, "Не удалось прочитать дату. Например: 25.12.2030 или 2030-12-25.", keyboard("Без даты"));
                    return true;
                }
                database.jdbc.update("UPDATE ws_telegram_list_dialog SET occasion=? WHERE chat_id=?", occasion, chat);
                step(chat, "EXPIRATION");
                askExpiration(chat);
            }
            case "EXPIRATION" -> {
                LocalDate expiration;
                try {
                    expiration = text.equals("Бессрочно") ? null : date(text);
                    if (expiration != null && (expiration.equals(LocalDate.MAX)
                            || dialog.occasion() != null && !expiration.isAfter(dialog.occasion()))) {
                        throw new DateTimeException("Expiration must follow occasion");
                    }
                } catch (DateTimeException failure) {
                    say(chat, "Укажите корректную дату строго позже праздника или выберите «Бессрочно».", keyboard("Бессрочно"));
                    return true;
                }
                database.jdbc.update("UPDATE ws_telegram_list_dialog SET expires_on=? WHERE chat_id=?", expiration, chat);
                step(chat, "ZONE");
                say(chat, "Укажите часовой пояс, как на сайте. Например: Europe/Moscow, Asia/Novosibirsk или UTC.",
                        List.of(List.of("Europe/Moscow", "UTC"), List.of("Отмена")));
            }
            case "ZONE" -> {
                ZoneId zone;
                try {
                    if (text.length() > 80) throw new DateTimeException("Zone too long");
                    zone = ZoneId.of(text);
                } catch (DateTimeException failure) {
                    say(chat, "Неизвестный часовой пояс. Например: Europe/Moscow или UTC.", keyboard("Europe/Moscow"));
                    return true;
                }
                database.jdbc.update("UPDATE ws_telegram_list_dialog SET zone_id=? WHERE chat_id=?", zone.getId(), chat);
                if (!validExpiration(chat, dialog.expiration(), zone)) return true;
                step(chat, "CONFIRM");
                say(chat, "Создать вишлист «" + dialog.title() + "»?\nДата праздника: "
                        + (dialog.occasion() == null ? "не указана" : dialog.occasion())
                        + "\nДоступен до: " + (dialog.expiration() == null ? "бессрочно" : dialog.expiration())
                        + "\nЧасовой пояс: " + zone.getId(), keyboard(SAVE));
            }
            case "CONFIRM" -> {
                if (!SAVE.equals(text)) {
                    say(chat, "Проверьте данные и нажмите «Создать вишлист» или «Отмена».", keyboard(SAVE));
                    return true;
                }
                ZoneId zone = ZoneId.of(dialog.zone());
                if (!validExpiration(chat, dialog.expiration(), zone)) return true;
                var created = lists.create(UUID.fromString(account),
                        new CreateList(dialog.title(), dialog.occasion(), dialog.expiration(), zone));
                clear(chat);
                new TelegramWishEditor(database, clock).select(account, chat, created.id());
            }
            case "OWNER_FRIEND" -> {
                if (!FRIEND_YES.equals(text) && !FRIEND_NO.equals(text)) {
                    say(chat, "Выберите, добавлять ли совладельца в друзья.", List.of(List.of(FRIEND_YES), List.of(FRIEND_NO), List.of("Отмена")));
                    return true;
                }
                if (!botUsername.matches("[A-Za-z0-9_]{5,32}")) throw new DomainException(VALIDATION);
                var invitation = lists.inviteOwner(UUID.fromString(account), UUID.fromString(dialog.list()), FRIEND_YES.equals(text));
                String link = "https://t.me/" + botUsername + "?start=ow_" + invitation.token();
                String share = "https://t.me/share/url?url=" + URLEncoder.encode(link, StandardCharsets.UTF_8);
                clear(chat);
                TelegramOutbox.inline(database, clock, chat,
                        "Приглашение второго владельца:\n" + link
                                + "\nПолучатель должен зарегистрироваться и подтвердить принятие. "
                                + (FRIEND_YES.equals(text) ? "После принятия вы также станете друзьями." : "В друзья автоматически не добавляем."),
                        List.of(List.of(Button.link("Отправить приглашение", share))));
            }
            default -> clear(chat);
        }
        return true;
    }

    void afterRegistration(long chat) {
        var tokens = database.jdbc.queryForList("SELECT invitation_token FROM ws_telegram_owner_offer WHERE chat_id=? AND expires_at>?",
                String.class, chat, clock.millis());
        if (!tokens.isEmpty()) {
            TelegramOutbox.inline(database, clock, chat, "У вас есть приглашение стать владельцем вишлиста. Посмотрите его перед принятием.",
                    List.of(List.of(Button.action("Посмотреть приглашение", "offer:" + tokens.getFirst()))));
        }
    }

    boolean callback(String account, long chat, String data) {
        if (!data.startsWith("owner:") && !data.startsWith("offer:") && !data.startsWith("decline:")) return false;
        if (account == null) throw new DomainException(FORBIDDEN);
        String[] parts = data.split(":", -1);
        if (parts.length != 2) throw new DomainException(VALIDATION);
        var tokens = database.jdbc.queryForList("SELECT invitation_token FROM ws_telegram_owner_offer WHERE chat_id=? AND expires_at>?",
                String.class, chat, clock.millis());
        if (tokens.isEmpty() || !tokens.getFirst().equals(parts[1])) throw new DomainException(EXPIRED);
        if (parts[0].equals("decline")) {
            database.jdbc.update("DELETE FROM ws_telegram_owner_offer WHERE chat_id=?", chat);
            say(chat, "Приглашение отклонено. Права владельца не добавлены.", TelegramWishEditor.HOME);
        } else if (parts[0].equals("offer")) {
            offer(account, chat, parts[1]);
        } else {
            var details = lists.ownerInvitationDetails(UUID.fromString(account), parts[1]);
            lists.acceptOwner(UUID.fromString(account), parts[1]);
            String list = database.jdbc.queryForObject("SELECT list_id FROM ws_invitation WHERE token=?", String.class, parts[1]);
            database.jdbc.update("DELETE FROM ws_telegram_owner_offer WHERE chat_id=?", chat);
            clear(chat);
            say(chat, "Теперь вы совладелец списка «" + details.listTitle() + "».", TelegramWishEditor.HOME);
            new TelegramWishEditor(database, clock).select(account, chat, UUID.fromString(list));
        }
        return true;
    }

    private void offer(String account, long chat, String token) {
        var details = lists.ownerInvitationDetails(UUID.fromString(account), token);
        TelegramOutbox.inline(database, clock, chat,
                "Вас приглашают стать совладельцем списка «" + details.listTitle()
                        + "». Вы сможете просматривать и добавлять желания."
                        + (details.addAsFriend() ? " После принятия вы также станете друзьями с пригласившим." : " Дружба автоматически не создаётся."),
                List.of(List.of(Button.action("Стать совладельцем", "owner:" + token)),
                        List.of(Button.action("Отклонить", "decline:" + token))));
    }

    private boolean validExpiration(long chat, LocalDate expiration, ZoneId zone) {
        if (expiration == null || !expiration.isBefore(LocalDate.now(clock.withZone(zone)))) return true;
        step(chat, "EXPIRATION");
        say(chat, "Срок доступности уже прошёл в выбранном часовом поясе. Укажите новую дату или выберите «Бессрочно».", keyboard("Бессрочно"));
        return false;
    }

    private void askExpiration(long chat) {
        say(chat, "До какой даты список доступен? Дата должна быть позже праздника. Формат: ДД.ММ.ГГГГ или ГГГГ-ММ-ДД. Можно выбрать «Бессрочно».", keyboard("Бессрочно"));
    }

    private Dialog dialog(long chat) {
        var rows = database.jdbc.query("SELECT * FROM ws_telegram_list_dialog WHERE chat_id=?", (rs, index) ->
                new Dialog(rs.getString("account_id"), rs.getString("step"), rs.getString("title"),
                        rs.getObject("occasion", LocalDate.class), rs.getObject("expires_on", LocalDate.class),
                        rs.getString("zone_id"), rs.getString("list_id"), rs.getLong("expires_at")), chat);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void step(long chat, String step) {
        database.jdbc.update("UPDATE ws_telegram_list_dialog SET step=?,expires_at=? WHERE chat_id=?", step, clock.millis() + LIFETIME, chat);
    }

    private void clear(long chat) {
        database.jdbc.update("DELETE FROM ws_telegram_list_dialog WHERE chat_id=?", chat);
    }

    private void clearEditor(long chat) {
        database.jdbc.update("DELETE FROM ws_telegram_dialog WHERE chat_id=?", chat);
    }

    private void say(long chat, String text, List<List<String>> keyboard) {
        TelegramOutbox.enqueue(database, clock, chat, text, keyboard);
    }

    private List<List<String>> keyboard(String... option) {
        return option.length == 0 ? List.of(List.of("Отмена")) : List.of(List.of(option[0]), List.of("Отмена"));
    }

    private static LocalDate date(String text) {
        if (text.matches("[0-9]{2}\\.[0-9]{2}\\.[0-9]{4}")) {
            return LocalDate.parse(text, DateTimeFormatter.ofPattern("dd.MM.uuuu").withResolverStyle(ResolverStyle.STRICT));
        }
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw new DateTimeException("Invalid date format");
        return LocalDate.parse(text);
    }

    private record Dialog(String account, String step, String title, LocalDate occasion,
                          LocalDate expiration, String zone, String list, long expires) {}
}

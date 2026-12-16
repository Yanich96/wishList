package ru.wishlist.persistence;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import ru.wishlist.contract.DomainException;

/** Persistent private-chat dialog. Called inside the bot's deduplicated transaction. */
final class TelegramWishEditor {
    static final String MENU = "Мои вишлисты";
    static final List<List<String>> HOME = List.of(List.of(MENU), List.of(TelegramListManager.NEW), List.of(TelegramCommunity.FRIENDS));
    private static final String ADD = "Добавить желание";
    private static final String VIEW = "Список желаний";
    private static final String CANCEL = "Отмена";
    private static final String SAVE = "Сохранить желание";
    private static final List<List<String>> ACTIONS = List.of(List.of(VIEW, ADD), List.of(TelegramCommunity.SHARE),
            List.of(TelegramListManager.INVITE), List.of(MENU), List.of(TelegramListManager.NEW), List.of(TelegramCommunity.FRIENDS));
    private static final List<List<String>> CONFIRM = List.of(List.of(SAVE), List.of("Изменить описание", CANCEL), List.of(MENU));
    private static final int PAGE_SIZE = 8;
    private final Database database;
    private final Clock clock;

    TelegramWishEditor(Database database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    void select(String account, long chat, UUID listId) {
        Owned list = owned(account, listId.toString());
        if (list == null) throw new DomainException(DomainException.Code.FORBIDDEN);
        put(chat, "SELECTED", list.id(), 1);
        say(chat, "Список «" + list.title() + "» открыт. Можно добавлять желания и управлять списком.", ACTIONS);
    }

    boolean handle(String account, long chat, String text) {
        String command = text.split("\\s+", 2)[0].split("@", 2)[0];
        if ("/cancel".equals(command)) {
            clear(chat);
            say(chat, "Добавление отменено. Выберите вишлист.", HOME);
            return true;
        }
        if (MENU.equals(text)) {
            clear(chat);
            put(chat, "CHOOSING", null, 1);
            lists(account, chat, 1);
            return true;
        }
        Dialog dialog = dialog(chat);
        if (dialog == null || text.startsWith("/")) {
            return false;
        }
        if (clock.millis() >= dialog.expires()) {
            clear(chat);
            say(chat, "Время диалога истекло. Нажмите «Мои вишлисты» и выберите список заново.", HOME);
            return true;
        }
        if (CANCEL.equals(text)) {
            if (dialog.list() == null) clear(chat);
            else put(chat, "SELECTED", dialog.list(), 1);
            say(chat, "Добавление отменено. Желание не сохранено.", dialog.list() == null ? HOME : ACTIONS);
            return true;
        }
        if ("CHOOSING".equals(dialog.step())) {
            if ("Ещё списки →".equals(text) || "← Предыдущие списки".equals(text)) {
                int page = Math.max(1, dialog.page() + (text.startsWith("Ещё") ? 1 : -1));
                lists(account, chat, page);
                return true;
            }
            var choices = database.jdbc.queryForList(
                    "SELECT list_id FROM ws_telegram_choice WHERE chat_id=? AND label=?", String.class, chat, text);
            if (choices.isEmpty()) {
                say(chat, "Выберите вишлист кнопкой ниже.", HOME);
                lists(account, chat, dialog.page());
                return true;
            }
            Owned list = owned(account, choices.getFirst());
            if (list == null) {
                clear(chat);
                say(chat, "Этот список больше недоступен. Выберите другой.", HOME);
            } else {
                put(chat, "SELECTED", list.id(), 1);
                say(chat, list.title() + (archived(list) ? "\nСписок в архиве: доступен только просмотр." : "\nЧто хотите сделать?"),
                        archived(list) ? List.of(List.of(VIEW), List.of(MENU)) : ACTIONS);
            }
            return true;
        }
        Owned list = owned(account, dialog.list());
        if (list == null) {
            clear(chat);
            say(chat, "Список больше недоступен. Выберите другой.", HOME);
            return true;
        }
        if ("SELECTED".equals(dialog.step())) {
            if (VIEW.equals(text) || text.equals("Ещё желания →") || text.equals("← Предыдущие желания")) {
                int page = VIEW.equals(text) ? 1 : Math.max(1, dialog.page() + (text.startsWith("Ещё") ? 1 : -1));
                view(chat, list, page);
            } else if (ADD.equals(text)) {
                if (editable(chat, list)) {
                    put(chat, "DESCRIPTION", list.id(), 1);
                    say(chat, "Что хотите получить? Введите описание желания (до 160 символов).", cancelKeyboard());
                }
            } else {
                say(chat, archived(list) ? "Выберите «Список желаний». Этот список в архиве."
                                : "Выберите «Список желаний» или «Добавить желание».",
                        archived(list) ? List.of(List.of(VIEW), List.of(MENU)) : ACTIONS);
            }
            return true;
        }
        if (!editable(chat, list)) return true;
        switch (dialog.step()) {
            case "DESCRIPTION" -> {
                if (text.isBlank() || text.length() > 160) {
                    say(chat, "Введите описание от 1 до 160 символов.", cancelKeyboard());
                } else {
                    database.jdbc.update("UPDATE ws_telegram_dialog SET description=?,url=NULL,price=NULL WHERE chat_id=?", text, chat);
                    step(chat, "LINK");
                    say(chat, "Пришлите ссылку на подарок (https://…) или нажмите «Без ссылки».", optional("Без ссылки"));
                }
            }
            case "LINK" -> {
                URI url = null;
                if (!"Без ссылки".equals(text)) {
                    try {
                        url = URI.create(text);
                        Values.marketplace(url);
                    } catch (IllegalArgumentException | DomainException failure) {
                        say(chat, "Нужна корректная ссылка, начинающаяся с https://, длиной до 2048 символов.", optional("Без ссылки"));
                        return true;
                    }
                }
                database.jdbc.update("UPDATE ws_telegram_dialog SET url=? WHERE chat_id=?", url == null ? null : url.toString(), chat);
                step(chat, "PRICE");
                say(chat, "Укажите цену в рублях, например 1500 или 1500,50. Можно выбрать «Без цены».", optional("Без цены"));
            }
            case "PRICE" -> {
                BigDecimal price = null;
                if (!"Без цены".equals(text)) {
                    try {
                        price = Values.price(new BigDecimal(text.replace(',', '.')));
                    } catch (IllegalArgumentException | DomainException failure) {
                        say(chat, "Введите неотрицательную цену с точностью до копеек, не более 9 999 999 999,99 ₽.", optional("Без цены"));
                        return true;
                    }
                }
                database.jdbc.update("UPDATE ws_telegram_dialog SET price=? WHERE chat_id=?", price, chat);
                step(chat, "CONFIRM");
                Dialog ready = dialog(chat);
                say(chat, "Добавить в «" + list.title() + "»?\n\n" + ready.description()
                        + (ready.url() == null ? "\nБез ссылки" : "\n" + ready.url())
                        + (price == null ? "\nБез цены" : "\n" + price.toPlainString() + " ₽"), CONFIRM);
            }
            case "CONFIRM" -> {
                if ("Изменить описание".equals(text)) {
                    step(chat, "DESCRIPTION");
                    say(chat, "Введите новое описание (до 160 символов). Ссылку и цену можно будет заполнить заново.", cancelKeyboard());
                } else if (SAVE.equals(text)) {
                    var service = new JdbcWishlists(database, clock);
                    if (dialog.url() == null) {
                        service.addText(UUID.fromString(account), UUID.fromString(list.id()), dialog.description(), dialog.price());
                    } else {
                        service.addProduct(UUID.fromString(account), UUID.fromString(list.id()),
                                dialog.description(), URI.create(dialog.url()), dialog.price());
                    }
                    put(chat, "SELECTED", list.id(), 1);
                    say(chat, "Желание добавлено в «" + list.title() + "». Оно уже доступно на сайте.", ACTIONS);
                } else say(chat, "Проверьте данные и нажмите «Сохранить желание» или «Отмена».", CONFIRM);
            }
            default -> {
                clear(chat);
                say(chat, "Выберите вишлист заново.", HOME);
            }
        }
        return true;
    }

    private void lists(String account, long chat, int page) {
        var rows = database.jdbc.query("""
                SELECT l.id,l.title,l.expires_on,l.zone_id FROM ws_list l
                JOIN ws_owner o ON o.list_id=l.id WHERE o.account_id=?
                ORDER BY l.sequence_id LIMIT ? OFFSET ?
                """, (rs, index) -> new Owned(rs.getString("id"), rs.getString("title"),
                rs.getObject("expires_on", LocalDate.class), ZoneId.of(rs.getString("zone_id"))),
                account, PAGE_SIZE + 1, (long) (page - 1) * PAGE_SIZE);
        database.jdbc.update("DELETE FROM ws_telegram_choice WHERE chat_id=?", chat);
        put(chat, "CHOOSING", null, page);
        var buttons = new ArrayList<List<String>>();
        for (int index = 0; index < Math.min(PAGE_SIZE, rows.size()); index++) {
            Owned list = rows.get(index);
            String label = ((long) (page - 1) * PAGE_SIZE + index + 1) + ". " + list.title() + (archived(list) ? " [архив]" : "");
            database.jdbc.update("INSERT INTO ws_telegram_choice(chat_id,label,list_id) VALUES (?,?,?)", chat, label, list.id());
            buttons.add(List.of(label));
        }
        var pages = new ArrayList<String>();
        if (page > 1) pages.add("← Предыдущие списки");
        if (rows.size() > PAGE_SIZE) pages.add("Ещё списки →");
        if (!pages.isEmpty()) buttons.add(pages);
        buttons.add(List.of(MENU));
        buttons.add(List.of(TelegramListManager.NEW));
        buttons.add(List.of(TelegramCommunity.FRIENDS));
        say(chat, rows.isEmpty() ? "У вас пока нет вишлистов. Нажмите «Новый список желаний»." : "Мои вишлисты · Страница " + page + "\nВыберите список:", buttons);
    }

    private void view(long chat, Owned list, int page) {
        var rows = database.jdbc.queryForList("""
                SELECT description,guest_hash,price,marketplace FROM ws_wish
                WHERE list_id=? ORDER BY sequence_id LIMIT ? OFFSET ?
                """, list.id(), PAGE_SIZE + 1, (long) (page - 1) * PAGE_SIZE);
        long total = database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish WHERE list_id=?", Long.class, list.id());
        long booked = database.jdbc.queryForObject("SELECT COUNT(*) FROM ws_wish WHERE list_id=? AND guest_hash IS NOT NULL", Long.class, list.id());
        var text = new StringBuilder(list.title()).append(archived(list) ? " [архив]" : "")
                .append("\nЗабронировано: ").append(booked).append(" из ").append(total)
                .append(" · Свободно: ").append(total - booked).append("\nСтраница ").append(page).append("\n");
        if (rows.isEmpty()) text.append("\nНа этой странице пока нет пожеланий.");
        for (var item : rows.subList(0, Math.min(PAGE_SIZE, rows.size()))) {
            text.append("\n").append(item.get("guest_hash") == null ? "Свободно: " : "Забронировано: ")
                    .append(TelegramOutbox.shorten((String) item.get("description"), 230));
            if (item.get("price") != null) text.append(" · ").append(item.get("price")).append(" ₽");
            if (item.get("marketplace") != null) text.append(" · ").append(item.get("marketplace"));
            text.append("\n");
        }
        var buttons = new ArrayList<List<String>>();
        var pages = new ArrayList<String>();
        if (page > 1) pages.add("← Предыдущие желания");
        if (rows.size() > PAGE_SIZE) pages.add("Ещё желания →");
        if (!pages.isEmpty()) buttons.add(pages);
        if (!archived(list)) {
            buttons.add(List.of(ADD));
            buttons.add(List.of(TelegramCommunity.SHARE));
            buttons.add(List.of(TelegramListManager.INVITE));
        }
        buttons.add(List.of(MENU));
        buttons.add(List.of(TelegramCommunity.FRIENDS));
        put(chat, "SELECTED", list.id(), page);
        say(chat, text.toString(), buttons);
    }

    private boolean editable(long chat, Owned list) {
        if (!archived(list)) return true;
        put(chat, "SELECTED", list.id(), 1);
        say(chat, "Список в архиве. Добавлять желания в него нельзя.", List.of(List.of(VIEW), List.of(MENU)));
        return false;
    }

    private Owned owned(String account, String id) {
        var rows = database.jdbc.query("""
                SELECT l.id,l.title,l.expires_on,l.zone_id FROM ws_list l
                JOIN ws_owner o ON o.list_id=l.id WHERE o.account_id=? AND l.id=?
                """, (rs, index) -> new Owned(rs.getString("id"), rs.getString("title"),
                rs.getObject("expires_on", LocalDate.class), ZoneId.of(rs.getString("zone_id"))), account, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private boolean archived(Owned list) {
        return list.expires() != null && !clock.instant().isBefore(list.expires().plusDays(1).atStartOfDay(list.zone()).toInstant());
    }

    private Dialog dialog(long chat) {
        var rows = database.jdbc.query("SELECT * FROM ws_telegram_dialog WHERE chat_id=?", (rs, index) ->
                new Dialog(rs.getString("step"), rs.getString("list_id"), rs.getInt("page_number"),
                        rs.getString("description"), rs.getString("url"), rs.getBigDecimal("price"), rs.getLong("expires_at")), chat);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void put(long chat, String step, String list, int page) {
        if (dialog(chat) == null) {
            database.jdbc.update("INSERT INTO ws_telegram_dialog(chat_id,step,list_id,page_number,expires_at) VALUES (?,?,?,?,?)",
                    chat, step, list, page, clock.millis() + 1_800_000);
        } else {
            database.jdbc.update("UPDATE ws_telegram_dialog SET step=?,list_id=?,page_number=?,description=NULL,url=NULL,price=NULL,expires_at=? WHERE chat_id=?",
                    step, list, page, clock.millis() + 1_800_000, chat);
        }
    }

    private void step(long chat, String step) {
        database.jdbc.update("UPDATE ws_telegram_dialog SET step=?,expires_at=? WHERE chat_id=?", step, clock.millis() + 1_800_000, chat);
    }

    private void clear(long chat) {
        database.jdbc.update("DELETE FROM ws_telegram_dialog WHERE chat_id=?", chat);
    }

    private void say(long chat, String text, List<List<String>> keyboard) {
        TelegramOutbox.enqueue(database, clock, chat, text, keyboard);
    }

    private List<List<String>> cancelKeyboard() {
        return List.of(List.of(CANCEL), List.of(MENU));
    }

    private List<List<String>> optional(String label) {
        return List.of(List.of(label, CANCEL), List.of(MENU));
    }
    private record Owned(String id, String title, LocalDate expires, ZoneId zone) {}
    private record Dialog(String step, String list, int page, String description, String url, BigDecimal price, long expires) {}
}

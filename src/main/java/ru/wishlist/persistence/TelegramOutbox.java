package ru.wishlist.persistence;

import java.time.Clock;
import java.util.UUID;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

import ru.wishlist.contract.TelegramMessenger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Persistent at-least-once delivery. Network calls never hold wishlist locks. */
public final class TelegramOutbox {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramOutbox.class);
    private final Database database;
    private final Clock clock;
    private final TelegramMessenger messenger;

    public TelegramOutbox(Database database, Clock clock, TelegramMessenger messenger) {
        this.database = database;
        this.clock = clock;
        this.messenger = messenger;
    }

    // Called inside the transaction that creates the event or handles the command.
    static void enqueue(Database database, Clock clock, long chat, String text) {
        enqueue(database, clock, chat, text, null);
    }

    static void enqueue(Database database, Clock clock, long chat, String text, List<List<String>> keyboard) {
        database.jdbc.update("""
                INSERT INTO ws_telegram_outbox(id,chat_id,message_text,available_at,reply_keyboard)
                VALUES (?,?,?,?,?)
                """, UUID.randomUUID().toString(), chat, shorten(text, 3900), clock.millis(),
                keyboard == null ? null : new JsonMapper().writeValueAsString(keyboard));
    }

    static String shorten(String text, int maximum) {
        if (text.length() <= maximum) return text;
        int end = maximum - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }

    static void inline(Database database, Clock clock, long chat, String text,
                       List<List<TelegramMessenger.Button>> keyboard) {
        database.jdbc.update("""
                INSERT INTO ws_telegram_outbox(id,chat_id,message_text,available_at,inline_keyboard)
                VALUES (?,?,?,?,?)
                """, UUID.randomUUID().toString(), chat, shorten(text, 3900), clock.millis(),
                new JsonMapper().writeValueAsString(keyboard));
    }

    static void callback(Database database, Clock clock, long chat, String callbackId) {
        database.jdbc.update("""
                INSERT INTO ws_telegram_outbox(id,chat_id,message_text,available_at,callback_query_id)
                VALUES (?,?,'',?,?)
                """, UUID.randomUUID().toString(), chat, clock.millis(), callbackId);
    }

    public void drain() {
        for (int count = 0; count < 20; count++) {
            Delivery item = claim();
            if (item == null) return;
            try {
                if (item.callbackId() != null) {
                    messenger.answerCallback(item.callbackId(), item.text());
                } else if (item.inlineKeyboard() != null) {
                    var rows = new JsonMapper().readTree(item.inlineKeyboard());
                    var keyboard = new java.util.ArrayList<List<TelegramMessenger.Button>>();
                    for (var row : rows) {
                        var buttons = new java.util.ArrayList<TelegramMessenger.Button>();
                        for (var button : row) {
                            buttons.add(new TelegramMessenger.Button(button.path("text").asText(),
                                    button.path("url").isTextual() ? button.path("url").asText() : null,
                                    button.path("callbackData").isTextual() ? button.path("callbackData").asText() : null));
                        }
                        keyboard.add(buttons);
                    }
                    messenger.sendInlineKeyboard(item.chat(), item.text(), keyboard);
                } else if (item.keyboard() == null) {
                    messenger.sendText(item.chat(), item.text());
                } else {
                    var rows = new JsonMapper().readTree(item.keyboard());
                    var keyboard = new java.util.ArrayList<List<String>>();
                    for (var row : rows) {
                        var labels = new java.util.ArrayList<String>();
                        for (var label : row) labels.add(label.asText());
                        keyboard.add(labels);
                    }
                    messenger.sendKeyboard(item.chat(), item.text(), keyboard);
                }
                database.wishlists(() -> {
                    database.jdbc.update("DELETE FROM ws_telegram_outbox WHERE id=?", item.id());
                    return null;
                });
                LOG.info("telegram_delivery event_id={} result=sent attempt={}", item.id(), item.attempts());
            } catch (RuntimeException failure) {
                // No tokens, message bodies or transport URLs in logs/errors.
                database.wishlists(() -> {
                    long delay = Math.min(3_600_000L, 5_000L << Math.min(item.attempts(), 10));
                    database.jdbc.update("UPDATE ws_telegram_outbox SET available_at=? WHERE id=?",
                            clock.millis() + delay, item.id());
                    return null;
                });
                LOG.warn("telegram_delivery event_id={} result=retry attempt={} error_type={}",
                        item.id(), item.attempts(), failure.getClass().getSimpleName());
            }
        }
    }

    private Delivery claim() {
        return database.wishlists(() -> {
            var rows = database.jdbc.query("""
                    SELECT id,chat_id,message_text,attempts,reply_keyboard,inline_keyboard,callback_query_id
                    FROM ws_telegram_outbox WHERE available_at<=?
                    ORDER BY CASE WHEN callback_query_id IS NOT NULL THEN 0 ELSE 1 END, sequence_id LIMIT 1
                    """, (rs, number) -> new Delivery(rs.getString("id"), rs.getLong("chat_id"),
                    rs.getString("message_text"), rs.getInt("attempts") + 1, rs.getString("reply_keyboard"),
                    rs.getString("inline_keyboard"), rs.getString("callback_query_id")), clock.millis());
            if (rows.isEmpty()) return null;
            Delivery item = rows.getFirst();
            // Lease lets another worker recover after a crashed process.
            database.jdbc.update("UPDATE ws_telegram_outbox SET available_at=?, attempts=? WHERE id=?",
                    clock.millis() + 60_000, item.attempts(), item.id());
            return item;
        });
    }

    private record Delivery(String id, long chat, String text, int attempts, String keyboard,
                            String inlineKeyboard, String callbackId) {}
}

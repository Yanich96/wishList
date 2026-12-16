package ru.wishlist.contract;

import java.util.List;

@FunctionalInterface
public interface TelegramMessenger {
    void sendText(long chatId, String text);

    default void sendKeyboard(long chatId, String text, List<List<String>> keyboard) {
        sendText(chatId, text);
    }

    record Button(String text, String url, String callbackData) {
        public static Button link(String text, String url) {
            return new Button(text, url, null);
        }

        public static Button action(String text, String data) {
            return new Button(text, null, data);
        }
    }

    default void sendInlineKeyboard(long chatId, String text, List<List<Button>> keyboard) {
        sendText(chatId, text);
    }

    default void answerCallback(String callbackId, String text) {
        throw new UnsupportedOperationException("Callback acknowledgements require a Telegram adapter");
    }
}

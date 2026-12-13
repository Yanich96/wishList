package ru.wishlist.contract;

import java.util.List;

@FunctionalInterface
public interface TelegramMessenger {
    void sendText(long chatId, String text);

    default void sendKeyboard(long chatId, String text, List<List<String>> keyboard) {
        sendText(chatId, text);
    }
}

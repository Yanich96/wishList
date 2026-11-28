package ru.wishlist.contract;

@FunctionalInterface
public interface TelegramMessenger {
    void sendText(long chatId, String text);
}

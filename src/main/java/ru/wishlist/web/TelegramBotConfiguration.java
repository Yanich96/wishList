package ru.wishlist.web;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import ru.wishlist.contract.TelegramMessenger;
import ru.wishlist.persistence.Database;
import ru.wishlist.persistence.TelegramOutbox;
import ru.wishlist.persistence.TelegramWishlistBot;

@Configuration
@EnableScheduling
public class TelegramBotConfiguration {
    @Bean
    TelegramWishlistBot wishlistBot(Database database, Clock clock,
                                   @Value("${wishlist.telegram.bot-username}") String botUsername) {
        return new TelegramWishlistBot(database, clock, botUsername);
    }

    @Bean
    TelegramMessenger telegramMessenger(@Value("${wishlist.telegram.enabled}") boolean enabled,
                                        @Value("${wishlist.telegram.bot-token}") String token) {
        if (enabled) return new TelegramSender(token);
        return (chat, text) -> { throw new IllegalStateException("Telegram has not been configured"); };
    }

    @Bean
    TelegramOutbox telegramOutbox(Database database, Clock clock, TelegramMessenger messenger) {
        return new TelegramOutbox(database, clock, messenger);
    }

    @Bean
    @ConditionalOnProperty(name = "wishlist.telegram.worker-enabled", havingValue = "true", matchIfMissing = true)
    DeliveryWorker telegramDeliveryWorker(TelegramOutbox outbox,
                                         @Value("${wishlist.telegram.enabled}") boolean enabled) {
        return new DeliveryWorker(outbox, enabled);
    }

    public static final class DeliveryWorker {
        private final TelegramOutbox outbox;
        private final boolean enabled;

        DeliveryWorker(TelegramOutbox outbox, boolean enabled) {
            this.outbox = outbox;
            this.enabled = enabled;
        }

        @Scheduled(fixedDelayString = "${wishlist.telegram.delivery-delay-ms:5000}", initialDelay = 1000)
        public void deliver() {
            if (enabled) outbox.drain();
        }
    }
}

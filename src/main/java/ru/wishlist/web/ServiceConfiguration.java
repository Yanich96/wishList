package ru.wishlist.web;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import ru.wishlist.contract.ServiceFactory.AuthPolicy;
import ru.wishlist.contract.TelegramAuthService;
import ru.wishlist.persistence.Database;
import ru.wishlist.persistence.JdbcTelegramAuthentication;
import ru.wishlist.persistence.JdbcWishlists;

@Configuration
public class ServiceConfiguration {
    @Bean
    Database database(DataSource source) {
        return new Database(source);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TelegramAuthService.MessageSender telegramSender(
            @Value("${wishlist.telegram.enabled}") boolean enabled,
            @Value("${wishlist.telegram.bot-token}") String token,
            @Value("${wishlist.telegram.bot-username}") String username,
            @Value("${wishlist.telegram.webhook-secret}") String webhookSecret,
            @Value("${wishlist.otp-secret}") String otpSecret
    ) {
        if (!enabled) {
            return (chatId, code) -> {
                throw new IllegalStateException("Telegram has not been configured");
            };
        }
        if (!token.matches("[0-9]+:[A-Za-z0-9_-]+") || !username.matches("[A-Za-z0-9_]{5,32}")
                || !webhookSecret.matches("[A-Za-z0-9_-]{32,256}") || otpSecret.length() < 32) {
            throw new IllegalStateException(
                    "Set TELEGRAM_BOT_TOKEN, TELEGRAM_BOT_USERNAME, TELEGRAM_WEBHOOK_SECRET (32+ chars), OTP_SECRET (32+ chars)"
            );
        }
        return new TelegramSender(token)::sendCode;
    }

    @Bean
    JdbcTelegramAuthentication authenticationService(
            Database database,
            Clock clock,
            TelegramAuthService.MessageSender sender,
            @Value("${wishlist.telegram.bot-username}") String username,
            @Value("${wishlist.telegram.webhook-secret}") String webhookSecret,
            @Value("${wishlist.otp-secret}") String secret
    ) {
        SecureRandom random = new SecureRandom();
        return new JdbcTelegramAuthentication(database, clock, sender,
                () -> String.format(java.util.Locale.ROOT, "%06d", random.nextInt(1000000)),
                new AuthPolicy(username, webhookSecret, Duration.ofMinutes(10), Duration.ofMinutes(5),
                        Duration.ofSeconds(60), 5),
                secret.isBlank() ? "disabled-unusable-otp-secret" : secret);
    }

    @Bean
    JdbcWishlists wishlistService(Database database, Clock clock) {
        return new JdbcWishlists(database, clock);
    }
}

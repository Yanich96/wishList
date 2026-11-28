package ru.wishlist.contract;

import java.time.Clock;
import java.time.Duration;

public interface ServiceFactory {
    record AuthPolicy(
            String botUsername,
            String webhookSecret,
            Duration challengeLifetime,
            Duration codeLifetime,
            Duration resendDelay,
            int maxAttempts
    ) {}

    TelegramAuthService auth(
            Clock clock,
            TelegramAuthService.MessageSender sender,
            TelegramAuthService.CodeGenerator codes,
            AuthPolicy policy
    );

    // Each call must return an isolated service with empty storage.
    WishlistService wishlists(Clock clock);
}

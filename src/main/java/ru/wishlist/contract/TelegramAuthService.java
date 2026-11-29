package ru.wishlist.contract;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

public interface TelegramAuthService {
    record LoginRequest(String login, String telegramHint, String browserSessionId) {}

    // Neither a code nor the bot's webhook secret may be returned to the browser.
    record Challenge(UUID id, URI botStartUrl, Instant expiresAt, boolean codeSent) {
        public Challenge(UUID id, URI botStartUrl, Instant expiresAt) {
            this(id, botStartUrl, expiresAt, false);
        }
    }

    // The adapter obtains these values from a verified Telegram webhook, never browser input.
    record BotStart(
            long updateId,
            String startToken,
            long telegramUserId,
            long chatId,
            String username,
            boolean privateChat
    ) {}

    record Account(UUID id, String login, long telegramUserId) {}

    interface MessageSender {
        void sendCode(long chatId, String code);
    }

    interface CodeGenerator {
        String nextCode();
    }

    Challenge begin(LoginRequest request);

    void onBotStart(String webhookSecret, BotStart start);

    void resend(UUID challengeId, String browserSessionId);

    Account verify(UUID challengeId, String browserSessionId, String code);
}

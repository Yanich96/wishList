package ru.wishlist.application;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.ServiceFactory.AuthPolicy;
import ru.wishlist.contract.TelegramAuthService;

import static ru.wishlist.contract.DomainException.Code.*;

/** Application service; delivery is a port, with no Telegram network calls here. */
public final class TelegramAuthentication implements TelegramAuthService {
    private final Clock clock;
    private final MessageSender sender;
    private final CodeGenerator codes;
    private final AuthPolicy policy;
    private final SecureRandom random = new SecureRandom();
    private final byte[] pepper = new byte[32];
    private final Map<UUID, LoginAttempt> attempts = new HashMap<>();
    private final Map<String, LoginAttempt> startTokens = new HashMap<>();
    private final Map<Long, Account> accounts = new HashMap<>();
    private final Map<String, Long> logins = new HashMap<>();
    private final Set<Long> deliveredUpdates = new HashSet<>();

    public TelegramAuthentication(Clock clock, MessageSender sender, CodeGenerator codes, AuthPolicy policy) {
        this.clock = clock;
        this.sender = sender;
        this.codes = codes;
        this.policy = policy;
        random.nextBytes(pepper);
    }

    @Override
    public synchronized Challenge begin(LoginRequest request) {
        if (request == null || request.login() == null
                || !request.login().matches("[A-Za-z][A-Za-z0-9_.-]{2,39}")
                || request.browserSessionId() == null || request.browserSessionId().isBlank()) {
            throw new DomainException(VALIDATION);
        }
        String hint = request.telegramHint();
        if (hint == null || !(hint.matches("@[A-Za-z0-9_]{3,32}") || hint.matches("\\+[1-9][0-9]{7,14}"))) {
            throw new DomainException(VALIDATION);
        }
        String token = randomToken();
        LoginAttempt attempt = new LoginAttempt(
                UUID.randomUUID(), request, clock.instant().plus(policy.challengeLifetime())
        );
        attempts.put(attempt.id, attempt);
        startTokens.put(token, attempt);
        return new Challenge(
                attempt.id,
                URI.create("https://t.me/" + policy.botUsername() + "?start=" + token),
                attempt.expiresAt
        );
    }

    @Override
    public synchronized void onBotStart(String secret, BotStart update) {
        if (secret == null || !MessageDigest.isEqual(
                policy.webhookSecret().getBytes(StandardCharsets.UTF_8),
                secret.getBytes(StandardCharsets.UTF_8)
        )) {
            throw new DomainException(FORBIDDEN);
        }
        if (update == null || !update.privateChat() || update.telegramUserId() <= 0
                || update.chatId() != update.telegramUserId()) {
            throw new DomainException(FORBIDDEN);
        }
        if (deliveredUpdates.contains(update.updateId())) {
            return;
        }
        LoginAttempt attempt = startTokens.get(update.startToken());
        if (attempt == null) {
            throw new DomainException(NOT_FOUND);
        }
        if (attempt.telegramId != null || attempt.consumed) {
            throw new DomainException(ALREADY_USED);
        }
        checkExpiration(attempt);
        String hint = attempt.request.telegramHint();
        if (hint.startsWith("@") && (update.username() == null
                || !hint.substring(1).equalsIgnoreCase(update.username()))) {
            throw new DomainException(TELEGRAM_IDENTITY_MISMATCH);
        }
        // State is committed only after the transport accepts the message.
        String code = sendCode(update.chatId());
        attempt.telegramId = update.telegramUserId();
        attempt.chatId = update.chatId();
        activateCode(attempt, code);
        deliveredUpdates.add(update.updateId());
    }

    @Override
    public synchronized void resend(UUID challengeId, String browserSessionId) {
        LoginAttempt attempt = attempt(challengeId, browserSessionId);
        checkLinked(attempt);
        if (attempt.failedAttempts >= policy.maxAttempts()) {
            throw new DomainException(ATTEMPTS_EXHAUSTED);
        }
        if (clock.instant().isBefore(attempt.sentAt.plus(policy.resendDelay()))) {
            throw new DomainException(RATE_LIMITED);
        }
        String code = sendCode(attempt.chatId);
        activateCode(attempt, code);
    }

    @Override
    public synchronized Account verify(UUID challengeId, String browserSessionId, String code) {
        LoginAttempt attempt = attempt(challengeId, browserSessionId);
        checkLinked(attempt);
        if (attempt.failedAttempts >= policy.maxAttempts()) {
            throw new DomainException(ATTEMPTS_EXHAUSTED);
        }
        if (!clock.instant().isBefore(attempt.codeExpiresAt)) {
            throw new DomainException(EXPIRED);
        }
        if (code == null || !MessageDigest.isEqual(attempt.codeHash, hash(attempt.id, code))) {
            attempt.failedAttempts++;
            throw new DomainException(INVALID_CODE);
        }
        Account existing = accounts.get(attempt.telegramId);
        if (existing != null) {
            consume(attempt);
            return existing;
        }
        String loginKey = attempt.request.login().toLowerCase(java.util.Locale.ROOT);
        if (logins.containsKey(loginKey)) {
            throw new DomainException(LOGIN_TAKEN);
        }
        Account account = new Account(UUID.randomUUID(), attempt.request.login(), attempt.telegramId);
        accounts.put(account.telegramUserId(), account);
        logins.put(loginKey, account.telegramUserId());
        consume(attempt);
        return account;
    }

    private LoginAttempt attempt(UUID id, String browserSessionId) {
        LoginAttempt attempt = attempts.get(id);
        if (attempt == null) {
            throw new DomainException(NOT_FOUND);
        }
        if (!attempt.request.browserSessionId().equals(browserSessionId)) {
            throw new DomainException(SESSION_MISMATCH);
        }
        if (attempt.consumed) {
            throw new DomainException(ALREADY_USED);
        }
        checkExpiration(attempt);
        return attempt;
    }

    private void checkExpiration(LoginAttempt attempt) {
        if (!clock.instant().isBefore(attempt.expiresAt)) {
            throw new DomainException(EXPIRED);
        }
    }

    private void checkLinked(LoginAttempt attempt) {
        if (attempt.telegramId == null) {
            throw new DomainException(NOT_LINKED);
        }
    }

    private String sendCode(long chatId) {
        String code = codes.nextCode();
        if (code == null || !code.matches("[0-9]{6}")) {
            throw new IllegalStateException("Code generator must provide six digits");
        }
        try {
            sender.sendCode(chatId, code);
        } catch (RuntimeException exception) {
            throw new DomainException(DELIVERY_FAILED);
        }
        return code;
    }

    private void activateCode(LoginAttempt attempt, String code) {
        attempt.codeHash = hash(attempt.id, code);
        attempt.sentAt = clock.instant();
        attempt.codeExpiresAt = attempt.sentAt.plus(policy.codeLifetime());
    }

    private void consume(LoginAttempt attempt) {
        attempt.consumed = true;
        attempt.codeHash = null;
    }

    private byte[] hash(UUID attemptId, String code) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(pepper);
            return digest.digest((attemptId + ":" + code).getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static final class LoginAttempt {
        private final UUID id;
        private final LoginRequest request;
        private final Instant expiresAt;
        private Long telegramId;
        private long chatId;
        private Instant sentAt;
        private Instant codeExpiresAt;
        private byte[] codeHash;
        private int failedAttempts;
        private boolean consumed;

        private LoginAttempt(UUID id, LoginRequest request, Instant expiresAt) {
            this.id = id;
            this.request = request;
            this.expiresAt = expiresAt;
        }
    }
}

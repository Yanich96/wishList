package ru.wishlist.persistence;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.jdbc.core.JdbcTemplate;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.ServiceFactory.AuthPolicy;
import ru.wishlist.contract.TelegramAuthService;

import static ru.wishlist.contract.DomainException.Code.*;
import static ru.wishlist.persistence.Values.*;

public final class JdbcTelegramAuthentication implements TelegramAuthService {
    private final Database database;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MessageSender sender;
    private final CodeGenerator codes;
    private final AuthPolicy policy;
    private final String otpSecret;

    public JdbcTelegramAuthentication(
            Database database, Clock clock, MessageSender sender, CodeGenerator codes,
            AuthPolicy policy, String otpSecret
    ) {
        this.database = database;
        this.jdbc = database.jdbc;
        this.clock = clock;
        this.sender = sender;
        this.codes = codes;
        this.policy = policy;
        this.otpSecret = otpSecret;
    }

    @Override
    public Challenge begin(LoginRequest request) {
        return database.auth(() -> {
            if (request == null || request.login() == null
                    || !request.login().matches("[A-Za-z][A-Za-z0-9_.-]{2,39}")
                    || request.browserSessionId() == null || request.browserSessionId().isBlank()
                    || request.browserSessionId().length() > 100) {
                throw new DomainException(VALIDATION);
            }
            String hint = normalizeHint(request.telegramHint());
            int recent = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM ws_login_attempt WHERE browser_id=? AND created_at>?
                    """, Integer.class, request.browserSessionId(), clock.millis() - 60000);
            if (recent >= 10) {
                throw new DomainException(RATE_LIMITED);
            }
            var loginOwners = jdbc.query(
                    "SELECT id, telegram_id FROM ws_account WHERE login_key=?",
                    (rs, row) -> new Identity(UUID.fromString(rs.getString("id")), rs.getLong("telegram_id")),
                    request.login().toLowerCase(Locale.ROOT));
            var telegramAccounts = hint.startsWith("@") ? jdbc.query("""
                    SELECT id, telegram_id FROM ws_account
                    WHERE LOWER(TRIM(telegram_username)) IN (?, ?)
                    """, (rs, row) -> new Identity(UUID.fromString(rs.getString("id")), rs.getLong("telegram_id")),
                    hint.substring(1), hint) : java.util.List.<Identity>of();
            if (!loginOwners.isEmpty()) {
                // Only a confirmed pair may start a repeat login. A missing legacy
                // handle must not turn an occupied login into a registration attempt.
                if (telegramAccounts.size() != 1
                        || !loginOwners.getFirst().id().equals(telegramAccounts.getFirst().id())) {
                    throw new DomainException(LOGIN_TAKEN);
                }
            } else if (!telegramAccounts.isEmpty()) {
                throw new DomainException(LOGIN_MISMATCH);
            }
            UUID id = UUID.randomUUID();
            String token = token();
            long expires = clock.instant().plus(policy.challengeLifetime()).toEpochMilli();
            jdbc.update("""
                    INSERT INTO ws_login_attempt(
                        id, login, telegram_hint, browser_id, start_token, expires_at, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, id(id), request.login(), hint, request.browserSessionId(), token, expires, clock.millis());
            boolean codeSent = !telegramAccounts.isEmpty();
            if (codeSent) {
                long telegramId = telegramAccounts.getFirst().telegramId();
                checkSendRate(telegramId);
                String code = deliver(telegramId);
                jdbc.update("UPDATE ws_login_attempt SET telegram_id=?, chat_id=? WHERE id=?",
                        telegramId, telegramId, id(id));
                activate(attempt(id, request.browserSessionId()), code);
            }
            return new Challenge(id, URI.create("https://t.me/" + policy.botUsername() + "?start=" + token),
                    java.time.Instant.ofEpochMilli(expires), codeSent);
        });
    }

    @Override
    public void onBotStart(String secret, BotStart start) {
        database.auth(() -> {
            if (secret == null || !MessageDigest.isEqual(
                    policy.webhookSecret().getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8)
            )) {
                throw new DomainException(FORBIDDEN);
            }
            if (start == null || !start.privateChat() || start.telegramUserId() <= 0
                    || start.chatId() != start.telegramUserId()) {
                throw new DomainException(FORBIDDEN);
            }
            if (jdbc.queryForObject("SELECT COUNT(*) FROM ws_telegram_update WHERE update_id=?",
                    Integer.class, start.updateId()) > 0) {
                return null;
            }
            var rows = jdbc.query("SELECT * FROM ws_login_attempt WHERE start_token=?",
                    (rs, number) -> attemptRow(rs), start.startToken());
            if (rows.isEmpty()) {
                throw new DomainException(NOT_FOUND);
            }
            Attempt attempt = rows.getFirst();
            if (attempt.consumed() || (attempt.telegramId() != null
                    && attempt.telegramId() != start.telegramUserId())) {
                throw new DomainException(ALREADY_USED);
            }
            checkExpiration(attempt);
            if (attempt.hint().startsWith("@") && (start.username() == null
                    || !attempt.hint().substring(1).equalsIgnoreCase(start.username()))) {
                throw new DomainException(TELEGRAM_IDENTITY_MISMATCH);
            }
            checkLoginOwner(attempt.login(), start.telegramUserId());
            rememberUsername(start.telegramUserId(), start.username());
            if (attempt.telegramId() != null) {
                return null; // Opening the optional bot link must not send a second code.
            }
            checkSendRate(start.telegramUserId());
            String code = deliver(start.chatId());
            jdbc.update("UPDATE ws_login_attempt SET telegram_id=?, chat_id=? WHERE id=?",
                    start.telegramUserId(), start.chatId(), id(attempt.id()));
            activate(attempt, code);
            jdbc.update("INSERT INTO ws_telegram_update(update_id) VALUES (?)", start.updateId());
            return null;
        });
    }

    @Override
    public void resend(UUID challengeId, String browserSessionId) {
        database.auth(() -> {
            Attempt attempt = attempt(challengeId, browserSessionId);
            linked(attempt);
            if (attempt.failures() >= policy.maxAttempts()) {
                throw new DomainException(ATTEMPTS_EXHAUSTED);
            }
            if (clock.millis() < attempt.sentAt() + policy.resendDelay().toMillis()) {
                throw new DomainException(RATE_LIMITED);
            }
            checkSendRate(attempt.telegramId());
            activate(attempt, deliver(attempt.chatId()));
            return null;
        });
    }

    @Override
    public Account verify(UUID challengeId, String browserSessionId, String code) {
        return database.auth(() -> {
            Attempt attempt = attempt(challengeId, browserSessionId);
            linked(attempt);
            if (attempt.failures() >= policy.maxAttempts()) {
                throw new DomainException(ATTEMPTS_EXHAUSTED);
            }
            if (clock.millis() >= attempt.codeExpiresAt()) {
                throw new DomainException(EXPIRED);
            }
            if (code == null || !MessageDigest.isEqual(
                    attempt.codeHash().getBytes(StandardCharsets.US_ASCII),
                    hash(attempt.id(), code).getBytes(StandardCharsets.US_ASCII)
            )) {
                jdbc.update("UPDATE ws_login_attempt SET failed_attempts=failed_attempts+1 WHERE id=?", id(attempt.id()));
                throw new DomainException(INVALID_CODE);
            }
            var existing = jdbc.query("SELECT * FROM ws_account WHERE telegram_id=?",
                    (rs, row) -> new Account(UUID.fromString(rs.getString("id")),
                            rs.getString("login"), rs.getLong("telegram_id")), attempt.telegramId());
            Account account;
            if (!existing.isEmpty()) {
                account = existing.getFirst();
                if (!account.login().equalsIgnoreCase(attempt.login())) {
                    throw new DomainException(LOGIN_MISMATCH);
                }
            } else {
                String loginKey = attempt.login().toLowerCase(Locale.ROOT);
                if (jdbc.queryForObject("SELECT COUNT(*) FROM ws_account WHERE login_key=?",
                        Integer.class, loginKey) > 0) {
                    throw new DomainException(LOGIN_TAKEN);
                }
                account = new Account(UUID.randomUUID(), attempt.login(), attempt.telegramId());
                jdbc.update("INSERT INTO ws_account(id, login, login_key, telegram_id) VALUES (?, ?, ?, ?)",
                        id(account.id()), account.login(), loginKey, account.telegramUserId());
                if (attempt.hint().startsWith("@") && jdbc.queryForObject(
                        "SELECT COUNT(*) FROM ws_account WHERE telegram_username=?",
                        Integer.class, attempt.hint().substring(1)) == 0) {
                    jdbc.update("UPDATE ws_account SET telegram_username=? WHERE id=?",
                            attempt.hint().substring(1), id(account.id()));
                }
            }
            jdbc.update("UPDATE ws_login_attempt SET consumed=TRUE, code_hash=NULL WHERE id=?", id(attempt.id()));
            return account;
        });
    }

    public Account account(UUID accountId) {
        return database.auth(() -> {
            var rows = jdbc.query("SELECT * FROM ws_account WHERE id=?", (rs, number) ->
                    new Account(UUID.fromString(rs.getString("id")), rs.getString("login"),
                            rs.getLong("telegram_id")), id(accountId));
            if (rows.isEmpty()) {
                throw new DomainException(NOT_FOUND);
            }
            return rows.getFirst();
        });
    }

    /** Called only for authenticated private Telegram webhook updates. */
    public void refreshTelegramUsername(String secret, long telegramId, long chatId, String username) {
        if (secret == null || !MessageDigest.isEqual(
                policy.webhookSecret().getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8)
        ) || telegramId <= 0 || telegramId != chatId) {
            throw new DomainException(FORBIDDEN);
        }
        database.auth(() -> {
            rememberUsername(telegramId, username);
            return null;
        });
    }

    private void rememberUsername(long telegramId, String username) {
        String normalized = username == null ? null : username.toLowerCase(Locale.ROOT);
        if (normalized != null && !normalized.matches("[a-z0-9_]{3,32}")) {
            throw new DomainException(VALIDATION);
        }
        if (normalized != null) {
            jdbc.update("""
                    UPDATE ws_account SET telegram_username=NULL
                    WHERE LOWER(TRIM(telegram_username)) IN (?, ?) AND telegram_id<>?
                    """, normalized, "@" + normalized, telegramId);
        }
        jdbc.update("UPDATE ws_account SET telegram_username=? WHERE telegram_id=?", normalized, telegramId);
    }

    private void checkLoginOwner(String login, long telegramId) {
        var owners = jdbc.queryForList("SELECT telegram_id FROM ws_account WHERE login_key=?",
                Long.class, login.toLowerCase(Locale.ROOT));
        if (!owners.isEmpty() && owners.getFirst() != telegramId) {
            throw new DomainException(LOGIN_TAKEN);
        }
    }

    private void checkSendRate(long telegramId) {
        int recent = jdbc.queryForObject("""
                SELECT COUNT(*) FROM ws_login_attempt WHERE telegram_id=? AND sent_at>?
                """, Integer.class, telegramId, clock.millis() - 60000);
        if (recent >= 10) {
            throw new DomainException(RATE_LIMITED);
        }
    }

    private String normalizeHint(String value) {
        if (value == null) throw new DomainException(VALIDATION);
        String hint = value.strip();
        if (hint.matches("\\+[1-9][0-9]{7,14}")) return hint;
        if (hint.startsWith("@")) hint = hint.substring(1);
        if (!hint.matches("[A-Za-z0-9_]{3,32}")) throw new DomainException(VALIDATION);
        return "@" + hint.toLowerCase(Locale.ROOT);
    }

    private Attempt attempt(UUID challengeId, String browserSessionId) {
        var rows = jdbc.query("SELECT * FROM ws_login_attempt WHERE id=?",
                (rs, number) -> attemptRow(rs), id(challengeId));
        if (rows.isEmpty()) {
            throw new DomainException(NOT_FOUND);
        }
        Attempt attempt = rows.getFirst();
        if (!attempt.browserId().equals(browserSessionId)) {
            throw new DomainException(SESSION_MISMATCH);
        }
        if (attempt.consumed()) {
            throw new DomainException(ALREADY_USED);
        }
        checkExpiration(attempt);
        return attempt;
    }

    private void checkExpiration(Attempt attempt) {
        if (clock.millis() >= attempt.expiresAt()) {
            throw new DomainException(EXPIRED);
        }
    }

    private void linked(Attempt attempt) {
        if (attempt.telegramId() == null) {
            throw new DomainException(NOT_LINKED);
        }
    }

    private String deliver(long chatId) {
        String code = codes.nextCode();
        if (code == null || !code.matches("[0-9]{6}")) {
            throw new IllegalStateException("Code generator must produce six digits");
        }
        try {
            sender.sendCode(chatId, code);
        } catch (RuntimeException exception) {
            throw new DomainException(DELIVERY_FAILED);
        }
        return code;
    }

    private void activate(Attempt attempt, String code) {
        jdbc.update("""
                UPDATE ws_login_attempt SET sent_at=?, code_expires_at=?, code_hash=? WHERE id=?
                """, clock.millis(), clock.instant().plus(policy.codeLifetime()).toEpochMilli(),
                hash(attempt.id(), code), id(attempt.id()));
    }

    private String hash(UUID attemptId, String code) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(otpSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((attemptId + ":" + code).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private Attempt attemptRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Attempt(UUID.fromString(rs.getString("id")), rs.getString("login"),
                rs.getString("telegram_hint"), rs.getString("browser_id"), rs.getLong("expires_at"),
                rs.getObject("telegram_id", Long.class), rs.getObject("chat_id", Long.class),
                rs.getObject("sent_at", Long.class), rs.getObject("code_expires_at", Long.class),
                rs.getString("code_hash"), rs.getInt("failed_attempts"), rs.getBoolean("consumed"));
    }

    private record Identity(UUID id, long telegramId) {}

    private record Attempt(
            UUID id, String login, String hint, String browserId, long expiresAt,
            Long telegramId, Long chatId, Long sentAt, Long codeExpiresAt,
            String codeHash, int failures, boolean consumed
    ) {}
}

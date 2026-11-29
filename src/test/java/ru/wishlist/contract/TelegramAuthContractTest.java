package ru.wishlist.contract;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static ru.wishlist.contract.ContractSupport.expect;
import static ru.wishlist.contract.DomainException.Code.*;
import static ru.wishlist.contract.TelegramAuthService.*;

@DisplayName("Регистрация и вход через код в Telegram")
class TelegramAuthContractTest {
    private static final String BROWSER = "browser-session-a";
    private static final String WEBHOOK_SECRET = "test-only-webhook-secret";
    private static final long TELEGRAM_ID = 8_000_000_001L;

    private final ContractSupport.MutableClock clock =
            new ContractSupport.MutableClock("2030-01-10T12:00:00Z");
    private final ContractSupport.RecordingTelegram telegram =
            new ContractSupport.RecordingTelegram();

    private TelegramAuthService auth;
    private long nextUpdateId;

    @BeforeEach
    void setUp() {
        AtomicInteger sequence = new AtomicInteger(123455);
        auth = ContractSupport.factory().auth(
                clock,
                telegram,
                () -> String.format("%06d", sequence.incrementAndGet()),
                new ServiceFactory.AuthPolicy(
                        "wishlist_test_bot",
                        WEBHOOK_SECRET,
                        Duration.ofMinutes(10),
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(60),
                        5
                )
        );
    }

    @Test
    @DisplayName("Начало регистрации выдаёт ссылку на бота, но не отправляет код по @username")
    void beginningReturnsBotLinkWithoutSendingMessage() {
        Challenge challenge = begin();

        assertNotNull(challenge.id());
        assertEquals("https", challenge.botStartUrl().getScheme());
        assertEquals("t.me", challenge.botStartUrl().getHost());
        assertEquals("/wishlist_test_bot", challenge.botStartUrl().getPath());
        assertTrue(startToken(challenge).matches("[A-Za-z0-9_-]{32,64}"));
        assertEquals(clock.instant().plusSeconds(600), challenge.expiresAt());
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("Каждой попытке входа соответствуют отдельные ID и токен привязки")
    void loginAttemptsHaveIndependentTokens() {
        Challenge first = begin();
        Challenge second = auth.begin(new LoginRequest("bob", "@bob", "another-browser"));

        assertNotEquals(first.id(), second.id());
        assertNotEquals(startToken(first), startToken(second));
    }

    @Test
    @DisplayName("Код приходит в личный Telegram-чат и подтверждает аккаунт")
    void registersOnlyAfterCodeVerification() {
        Challenge challenge = begin();
        link(challenge);

        assertEquals(1, telegram.deliveries.size());
        assertEquals(TELEGRAM_ID, telegram.deliveries.getFirst().chatId());
        assertTrue(telegram.lastCode().matches("[0-9]{6}"));

        Account account = auth.verify(challenge.id(), BROWSER, telegram.lastCode());

        assertNotNull(account.id());
        assertEquals("alice", account.login());
        assertEquals(TELEGRAM_ID, account.telegramUserId());
    }

    @Test
    @DisplayName("Телефон является только подсказкой: отправка возможна после запуска бота")
    void phoneHintDoesNotProvideTelegramIdentity() {
        Challenge challenge = auth.begin(new LoginRequest("alice", "+79991234567", BROWSER));
        assertTrue(telegram.deliveries.isEmpty());

        auth.onBotStart(WEBHOOK_SECRET, update(challenge, TELEGRAM_ID, null, true));
        Account account = auth.verify(challenge.id(), BROWSER, telegram.lastCode());

        assertEquals(TELEGRAM_ID, account.telegramUserId());
    }

    @Test
    @DisplayName("@username сравнивается без учёта регистра")
    void usernameComparisonIsCaseInsensitive() {
        Challenge challenge = auth.begin(new LoginRequest("alice", "@AlIcE", BROWSER));
        link(challenge);

        assertEquals(TELEGRAM_ID, auth.verify(challenge.id(), BROWSER, telegram.lastCode()).telegramUserId());
    }

    @Test
    @DisplayName("Другой Telegram-пользователь не может подтвердить введённый @username")
    void anotherTelegramIdentityIsRejected() {
        Challenge challenge = begin();

        expect(TELEGRAM_IDENTITY_MISMATCH, () -> auth.onBotStart(
                WEBHOOK_SECRET,
                update(challenge, 90002L, "mallory", true)
        ));
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("Webhook без правильного секрета не может привязать аккаунт")
    void forgedWebhookIsRejected() {
        Challenge challenge = begin();

        expect(FORBIDDEN, () -> auth.onBotStart("wrong-secret", update(challenge, TELEGRAM_ID, "alice", true)));
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("Код нельзя отправить в групповой чат")
    void groupChatsAreRejected() {
        Challenge challenge = begin();

        expect(FORBIDDEN, () -> auth.onBotStart(
                WEBHOOK_SECRET,
                new BotStart(++nextUpdateId, startToken(challenge), TELEGRAM_ID, -100123L, "alice", false)
        ));
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("Неизвестный start-токен не создаёт аккаунт и не отправляет сообщения")
    void unknownStartTokenIsRejected() {
        expect(NOT_FOUND, () -> auth.onBotStart(
                WEBHOOK_SECRET,
                new BotStart(++nextUpdateId, "unknown-token", TELEGRAM_ID, TELEGRAM_ID, "alice", true)
        ));
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("Повторная доставка одного Telegram update не дублирует SMS-подобное сообщение")
    void duplicateWebhookIsIdempotent() {
        Challenge challenge = begin();
        BotStart update = update(challenge, TELEGRAM_ID, "alice", true);

        auth.onBotStart(WEBHOOK_SECRET, update);
        auth.onBotStart(WEBHOOK_SECRET, update);

        assertEquals(1, telegram.deliveries.size());
    }

    @Test
    @DisplayName("Использованный start-токен нельзя перепривязать другому аккаунту")
    void consumedStartTokenCannotBeRebound() {
        Challenge challenge = begin();
        link(challenge);

        expect(ALREADY_USED, () -> auth.onBotStart(
                WEBHOOK_SECRET,
                update(challenge, 90002L, "alice", true)
        ));
        assertEquals(1, telegram.deliveries.size());
    }

    @Test
    @DisplayName("На границе 10 минут ссылка привязки уже недействительна")
    void challengeExpiresAtExactBoundary() {
        Challenge challenge = begin();
        clock.advance(Duration.ofMinutes(10));

        expect(EXPIRED, () -> link(challenge));
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("До запуска бота код не может подтвердить вход")
    void unlinkedChallengeCannotBeVerified() {
        Challenge challenge = begin();

        expect(NOT_LINKED, () -> auth.verify(challenge.id(), BROWSER, "123456"));
    }

    @Test
    @DisplayName("Код привязан к браузерной сессии, в которой начат вход")
    void codeCannotBeUsedFromAnotherBrowser() {
        Challenge challenge = begin();
        link(challenge);
        String code = telegram.lastCode();

        expect(SESSION_MISMATCH, () -> auth.verify(challenge.id(), "stolen-browser", code));
        assertEquals(TELEGRAM_ID, auth.verify(challenge.id(), BROWSER, code).telegramUserId());
    }

    @Test
    @DisplayName("Неверный код не подтверждает регистрацию, правильный продолжает работать")
    void incorrectCodeDoesNotAuthenticate() {
        Challenge challenge = begin();
        link(challenge);

        expect(INVALID_CODE, () -> auth.verify(challenge.id(), BROWSER, "000000"));
        assertNotNull(auth.verify(challenge.id(), BROWSER, telegram.lastCode()).id());
    }

    @Test
    @DisplayName("После пяти неверных попыток даже правильный код отклоняется")
    void fiveWrongAttemptsLockChallenge() {
        Challenge challenge = begin();
        link(challenge);
        String code = telegram.lastCode();

        for (int attempt = 0; attempt < 5; attempt++) {
            expect(INVALID_CODE, () -> auth.verify(challenge.id(), BROWSER, "000000"));
        }

        expect(ATTEMPTS_EXHAUSTED, () -> auth.verify(challenge.id(), BROWSER, code));
    }

    @Test
    @DisplayName("Код действует до 5 минут, а ровно через 5 минут уже истёк")
    void codeExpiresAtExactBoundary() {
        Challenge challenge = begin();
        link(challenge);
        clock.advance(Duration.ofMinutes(5));

        expect(EXPIRED, () -> auth.verify(challenge.id(), BROWSER, telegram.lastCode()));
    }

    @Test
    @DisplayName("Код работает за секунду до истечения срока")
    void codeWorksImmediatelyBeforeExpiry() {
        Challenge challenge = begin();
        link(challenge);
        clock.advance(Duration.ofSeconds(299));

        assertNotNull(auth.verify(challenge.id(), BROWSER, telegram.lastCode()).id());
    }

    @Test
    @DisplayName("Успешно использованный код одноразовый")
    void verifiedCodeCannotBeReplayed() {
        Challenge challenge = begin();
        link(challenge);
        String code = telegram.lastCode();
        auth.verify(challenge.id(), BROWSER, code);

        expect(ALREADY_USED, () -> auth.verify(challenge.id(), BROWSER, code));
    }

    @Test
    @DisplayName("Отправка нового кода ограничена 60 секундами")
    void resendCooldownHasExactBoundary() {
        Challenge challenge = begin();
        link(challenge);
        clock.advance(Duration.ofSeconds(59));

        expect(RATE_LIMITED, () -> auth.resend(challenge.id(), BROWSER));
        assertEquals(1, telegram.deliveries.size());

        clock.advance(Duration.ofSeconds(1));
        auth.resend(challenge.id(), BROWSER);
        assertEquals(2, telegram.deliveries.size());
    }

    @Test
    @DisplayName("Повторная отправка аннулирует старый код")
    void resendInvalidatesPreviousCode() {
        Challenge challenge = begin();
        link(challenge);
        String oldCode = telegram.lastCode();
        clock.advance(Duration.ofSeconds(60));
        auth.resend(challenge.id(), BROWSER);
        String newCode = telegram.lastCode();

        assertNotEquals(oldCode, newCode);
        expect(INVALID_CODE, () -> auth.verify(challenge.id(), BROWSER, oldCode));
        assertNotNull(auth.verify(challenge.id(), BROWSER, newCode).id());
    }

    @Test
    @DisplayName("Повторная отправка не обнуляет счётчик неверных попыток")
    void resendCannotResetAttemptBudget() {
        Challenge challenge = begin();
        link(challenge);
        for (int attempt = 0; attempt < 4; attempt++) {
            expect(INVALID_CODE, () -> auth.verify(challenge.id(), BROWSER, "000000"));
        }
        clock.advance(Duration.ofSeconds(60));
        auth.resend(challenge.id(), BROWSER);

        expect(INVALID_CODE, () -> auth.verify(challenge.id(), BROWSER, "000000"));
        expect(ATTEMPTS_EXHAUSTED, () -> auth.verify(challenge.id(), BROWSER, telegram.lastCode()));
    }

    @Test
    @DisplayName("Сбой Telegram не должен выглядеть как успешная отправка")
    void deliveryFailureIsExplicitAndCanBeRetried() {
        Challenge challenge = begin();
        BotStart update = update(challenge, TELEGRAM_ID, "alice", true);
        telegram.unavailable = true;

        expect(DELIVERY_FAILED, () -> auth.onBotStart(WEBHOOK_SECRET, update));
        assertTrue(telegram.deliveries.isEmpty());

        telegram.unavailable = false;
        auth.onBotStart(WEBHOOK_SECRET, update);
        assertNotNull(auth.verify(challenge.id(), BROWSER, telegram.lastCode()).id());
    }

    @Test
    @DisplayName("Повторный вход с изменившимся @username возвращает тот же аккаунт по Telegram ID")
    void telegramIdIsStableIdentityInsteadOfMutableUsername() {
        Challenge first = begin();
        link(first);
        Account registered = auth.verify(first.id(), BROWSER, telegram.lastCode());

        Challenge refresh = auth.begin(new LoginRequest("unused_login", "alice_new", BROWSER));
        auth.onBotStart(WEBHOOK_SECRET, update(refresh, TELEGRAM_ID, "alice_new", true));
        expect(LOGIN_MISMATCH, () -> auth.verify(refresh.id(), BROWSER, telegram.lastCode()));
        Challenge second = auth.begin(new LoginRequest("alice", "alice_new", BROWSER));
        Account loggedIn = auth.verify(second.id(), BROWSER, telegram.lastCode());

        assertEquals(registered.id(), loggedIn.id());
        assertEquals(registered.telegramUserId(), loggedIn.telegramUserId());
    }

    @Test
    @DisplayName("Один Telegram ID не может создать второй аккаунт через другой логин")
    void changingRequestedLoginDoesNotCreateAnotherAccount() {
        Challenge first = begin();
        link(first);
        Account registered = auth.verify(first.id(), BROWSER, telegram.lastCode());

        expect(LOGIN_MISMATCH, () -> auth.begin(new LoginRequest("alice_second", "@alice", BROWSER)));
    }

    @Test
    @DisplayName("Код одной попытки входа не подходит к другой попытке")
    void codeCannotBeMovedBetweenChallenges() {
        Challenge first = begin();
        link(first);
        String firstCode = telegram.lastCode();

        Challenge second = auth.begin(new LoginRequest("bob", "@bob", "browser-b"));
        auth.onBotStart(WEBHOOK_SECRET, update(second, 90002L, "bob", true));
        String secondCode = telegram.lastCode();

        expect(INVALID_CODE, () -> auth.verify(second.id(), "browser-b", firstCode));
        assertEquals(90002L, auth.verify(second.id(), "browser-b", secondCode).telegramUserId());
        assertEquals(TELEGRAM_ID, auth.verify(first.id(), BROWSER, firstCode).telegramUserId());
    }

    @Test
    @DisplayName("Другой Telegram ID не может занять существующий логин")
    void anotherTelegramAccountCannotTakeLogin() {
        Challenge first = begin();
        link(first);
        auth.verify(first.id(), BROWSER, telegram.lastCode());

        expect(LOGIN_TAKEN, () -> auth.begin(new LoginRequest("alice", "@bob", "browser-b")));
    }

    @Test
    void returningUserReceivesCodeWithoutOpeningBotAndOptionalStartDoesNotSendTwice() {
        Challenge first = auth.begin(new LoginRequest("alice", "Alice", BROWSER));
        assertFalse(first.codeSent());
        link(first);
        Account account = auth.verify(first.id(), BROWSER, telegram.lastCode());
        int deliveries = telegram.deliveries.size();

        Challenge next = auth.begin(new LoginRequest("alice", "@ALICE", "another-browser"));
        assertTrue(next.codeSent());
        assertEquals(deliveries + 1, telegram.deliveries.size());
        link(next);
        assertEquals(deliveries + 1, telegram.deliveries.size());
        expect(SESSION_MISMATCH, () -> auth.verify(next.id(), BROWSER, telegram.lastCode()));
        assertEquals(account.id(), auth.verify(next.id(), "another-browser", telegram.lastCode()).id());
    }

    @Test
    void automaticDeliveryFailureIsVisibleAndCanBeRetriedFromForm() {
        Challenge first = begin();
        link(first);
        auth.verify(first.id(), BROWSER, telegram.lastCode());
        telegram.unavailable = true;
        expect(DELIVERY_FAILED, () -> auth.begin(new LoginRequest("alice", "alice", BROWSER)));
        telegram.unavailable = false;
        Challenge next = auth.begin(new LoginRequest("alice", "alice", BROWSER));
        assertTrue(next.codeSent());
        assertEquals(TELEGRAM_ID, auth.verify(next.id(), BROWSER, telegram.lastCode()).telegramUserId());
    }

    @Test
    void automaticCodesAreRateLimitedAcrossBrowsersForSameTelegramAccount() {
        Challenge first = begin();
        link(first);
        auth.verify(first.id(), BROWSER, telegram.lastCode());
        for (int browser = 0; browser < 9; browser++) {
            assertTrue(auth.begin(new LoginRequest("alice", "alice", "browser-" + browser)).codeSent());
        }
        expect(RATE_LIMITED, () -> auth.begin(new LoginRequest("alice", "alice", "one-more-browser")));
        assertEquals(10, telegram.deliveries.size());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "a", "contains space", "<script>", "' OR '1'='1"})
    @DisplayName("Некорректный логин отклоняется до отправки сообщения")
    void invalidLoginIsRejected(String login) {
        expect(VALIDATION, () -> auth.begin(new LoginRequest(login, "@alice", BROWSER)));
        assertTrue(telegram.deliveries.isEmpty());
    }

    @Test
    @DisplayName("Несуществующая попытка входа не подтверждается")
    void unknownChallengeIsRejected() {
        expect(NOT_FOUND, () -> auth.verify(UUID.randomUUID(), BROWSER, "123456"));
    }

    private Challenge begin() {
        return auth.begin(new LoginRequest("alice", "@alice", BROWSER));
    }

    private void link(Challenge challenge) {
        auth.onBotStart(WEBHOOK_SECRET, update(challenge, TELEGRAM_ID, "alice", true));
    }

    private BotStart update(Challenge challenge, long telegramId, String username, boolean privateChat) {
        return new BotStart(++nextUpdateId, startToken(challenge), telegramId, telegramId, username, privateChat);
    }

    private String startToken(Challenge challenge) {
        String query = challenge.botStartUrl().getRawQuery();
        assertNotNull(query);
        assertTrue(query.startsWith("start="));
        return query.substring("start=".length());
    }
}

package ru.wishlist.web;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import ru.wishlist.ServerApplication;
import ru.wishlist.contract.TelegramAuthService.MessageSender;
import ru.wishlist.contract.TelegramMessenger;
import ru.wishlist.persistence.Database;
import ru.wishlist.persistence.TelegramOutbox;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {ServerApplication.class, HttpApiTest.Support.class},
        properties = {
                "spring.datasource.url=jdbc:h2:mem:http-api;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000",
                "wishlist.telegram.enabled=true",
                "wishlist.telegram.worker-enabled=false",
                "wishlist.telegram.bot-token=12345:test_token",
                "wishlist.telegram.bot-username=wishlist_tests_bot",
                "wishlist.telegram.webhook-secret=webhook_secret_for_tests_32_characters",
                "wishlist.otp-secret=persistent_otp_secret_for_tests_32_characters",
                "wishlist.public-base-url=https://wishlist.example.org"
        }
)
class HttpApiTest {
    private static final String WEBHOOK = "webhook_secret_for_tests_32_characters";
    private static final AtomicInteger IDENTITIES = new AtomicInteger(1000);
    private final JsonMapper json = new JsonMapper();

    @LocalServerPort
    int port;

    @Autowired
    RecordingSender telegram;

    @Autowired
    RecordingMessages telegramMessages;

    @Autowired
    TelegramOutbox outbox;

    @Autowired
    Database database;

    @Autowired
    AdjustableClock clock;

    @BeforeEach
    void resetClock() {
        clock.now.set(Instant.parse("2030-01-10T12:00:00Z"));
    }

    @Test
    void browserInterfaceAndAssetsArePublicWhileOwnerApiStillRequiresLogin() throws Exception {
        HttpClient browser = HttpClient.newHttpClient();
        HttpResponse<String> home = browser.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, home.statusCode());
        assertTrue(home.headers().firstValue("content-type").orElse("").contains("text/html"));
        assertTrue(home.body().contains("Тёплые желания"));
        assertTrue(home.headers().firstValue("content-security-policy").orElse("")
                .contains("script-src 'self'"));
        for (String asset : new String[]{"/assets/app.js", "/assets/app.css"}) {
            HttpResponse<String> response = browser.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + asset)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertFalse(response.body().isBlank());
        }
        assertEquals(401, client().get("/api/lists").status());
        assertEquals("UP", client().get("/api/health").data().path("status").asText());
        Response readiness = client().get("/api/health/readiness");
        assertEquals(200, readiness.status());
        assertEquals("UP", readiness.data().path("status").asText());
        assertTrue(client().get("/api/health").headers().firstValue("X-Request-ID").isPresent());
        Response site = client().get("/api/public/site");
        assertEquals(200, site.status());
        assertEquals("https://wishlist.example.org", site.data().path("baseUrl").asText());
        assertEquals("https://t.me/wishlist_tests_bot", site.data().path("telegramBotUrl").asText());
        assertEquals(2, site.data().size(), "Public link configuration must expose only public addresses");
    }

    @Test
    void httpClientsCannotBypassOccasionAndExpirationOrdering() throws Exception {
        Client owner = registered();
        for (String expiration : new String[]{"2030-05-09", "2030-05-10"}) {
            Response rejected = owner.post("/api/lists", Map.of(
                    "title", "Праздник", "occasionDate", "2030-05-10",
                    "expiresOn", expiration, "zone", "Europe/Moscow"));
            assertEquals(400, rejected.status());
            assertEquals("EXPIRATION_BEFORE_OCCASION", rejected.data().path("code").asText());
        }
        String list = owner.post("/api/lists", Map.of(
                "title", "Праздник", "occasionDate", "2030-05-10",
                "expiresOn", "2030-05-11", "zone", "Europe/Moscow")).data().path("id").asText();
        Response rejected = owner.send("PATCH", "/api/lists/" + list + "/expiration",
                Map.of("expiresOn", "2030-05-10"), true);
        assertEquals(400, rejected.status());
        assertEquals("EXPIRATION_BEFORE_OCCASION", rejected.data().path("code").asText());
        assertEquals("2030-05-11", owner.get("/api/lists/" + list).data().path("expiresOn").asText());
    }

    @Test
    void publicSessionRequiresNoLoginAndAllBrowserWritesRequireCsrf() throws Exception {
        Client client = client();
        assertFalse(client.get("/api/session").data().path("authenticated").asBoolean());
        assertEquals(401, client.get("/api/lists").status());
        assertEquals(403, client.send("POST", "/api/guest/session", Map.of("displayName", "Гость"), false).status());
        assertEquals(403, client.send("POST", "/api/auth/challenges",
                Map.of("login", "alice", "telegramHint", "@alice"), false).status());
        assertEquals(403, client.send("POST", "/api/auth/logout", null, false).status());
        assertTrue(client.cookies.getCookieStore().getCookies().stream().anyMatch(cookie -> cookie.isHttpOnly()));
    }

    @Test
    void verifiedPrivateWebhookCommandsAndBookingNotificationsUseTheTextTransport() throws Exception {
        Client owner = registered();
        String ownerId = owner.get("/api/session").data().path("user").path("id").asText();
        long chat = database.jdbc.queryForObject("SELECT telegram_id FROM ws_account WHERE id=?", Long.class, ownerId);
        String list = createList(owner, null);
        String item = owner.post("/api/lists/" + list + "/items",
                Map.of("kind", "TEXT", "description", "Подарок для проверки уведомления")).data().path("id").asText();
        String share = owner.post("/api/lists/" + list + "/share", null).data().path("token").asText();
        Client guest = client();
        guest.post("/api/guest/session", Map.of("displayName", "Гость"));
        assertEquals(200, guest.post("/api/guest/reservations/" + share + "/" + item, null).status());
        var command = Map.<String, Object>of("update_id", IDENTITIES.incrementAndGet(), "message", Map.of(
                "text", "/wishlists", "from", Map.of("id", chat), "chat", Map.of("id", chat, "type", "private")));
        assertEquals(403, webhook(command, "incorrect-secret").status());
        assertTrue(webhook(command, WEBHOOK).data().path("handled").asBoolean());
        assertTrue(webhook(command, WEBHOOK).data().path("handled").asBoolean());
        for (int pass = 0; pass < 5; pass++) outbox.drain();
        var replies = telegramMessages.messages.stream().filter(message -> message.chat() == chat).toList();
        assertEquals(2, replies.size());
        assertTrue(replies.stream().anyMatch(message -> message.text().contains("Подарок для проверки уведомления")));
        assertTrue(replies.stream().anyMatch(message -> message.text().contains("/wish_1")));
    }

    @Test
    void ownerAndAnonymousGuestCanUsePricesReservationsAndCancellation() throws Exception {
        Client owner = registered();
        String list = createList(owner, null);
        String share = owner.post("/api/lists/" + list + "/share", null).data().path("token").asText();
        String product = owner.post("/api/lists/" + list + "/items", Map.of(
                "kind", "PRODUCT", "description", "Книга", "url", "https://ozon.ru/product/1/", "price", "900.00"
        )).data().path("id").asText();
        String[] items = new String[4];
        items[0] = product;
        for (int index = 1; index < 4; index++) {
            items[index] = owner.post("/api/lists/" + list + "/items", Map.of(
                    "kind", "TEXT", "description", "Подарок " + index
            )).data().path("id").asText();
        }
        Client guest = client();
        String publicPath = "/api/public/lists/" + share;
        Response price = guest.get(publicPath + "/marketplaces/OZON/items?maxPrice=1000&includeUnpriced=false");
        assertEquals(1, price.data().size());
        Response opened = guest.post("/api/guest/session", Map.of("displayName", "Катя"));
        assertFalse(opened.data().has("token"));
        assertTrue(opened.headers().firstValue("set-cookie").orElseThrow().contains("HttpOnly"));
        for (int index = 0; index < 3; index++) {
            assertEquals(200, guest.post("/api/guest/reservations/" + share + "/" + items[index], null).status());
        }
        Response fourth = guest.post("/api/guest/reservations/" + share + "/" + items[3], null);
        assertEquals(409, fourth.status());
        assertEquals("RESERVATION_LIMIT", fourth.data().path("code").asText());
        guest.post("/api/guest/session", Map.of("displayName", "Другое имя"));
        assertEquals(409, guest.post("/api/guest/reservations/" + share + "/" + items[3], null).status());
        assertTrue(guest.get(publicPath + "/items").data().path("marketplaceGroups").isEmpty());
        assertEquals(3, guest.get("/api/guest/reservations/" + share).data().size());
        assertEquals(1, guest.get(publicPath + "/items").data().path("textWishes").size());
        assertEquals(3, owner.get("/api/lists/" + list + "/items").data().path("textWishes").size());
        assertEquals(200, guest.send("DELETE", "/api/guest/reservations/" + share + "/" + product, null, true).status());
        assertEquals(1, guest.get(publicPath + "/items").data().path("marketplaceGroups").path("OZON").size());
    }

    @Test
    void actorComesFromSessionAndUnknownBodyFieldsAreRejected() throws Exception {
        Client owner = registered();
        Client stranger = registered();
        String list = createList(owner, null);
        assertEquals(403, stranger.post("/api/lists/" + list + "/items", Map.of(
                "kind", "TEXT", "description", "Чужой подарок"
        )).status());
        assertEquals(400, stranger.post("/api/lists", Map.of(
                "title", "Подмена", "zone", "Europe/Moscow", "actor", owner.get("/api/session").data().path("user").path("id").asText()
        )).status());
        assertEquals(401, client().post("/api/lists", Map.of("title", "Гость", "zone", "Europe/Moscow")).status());
    }

    @Test
    void forgedTelegramWebhookCannotAuthenticateAndCodeIsNeverReturnedByApi() throws Exception {
        Client client = client();
        int identity = IDENTITIES.incrementAndGet();
        String login = "user" + identity;
        Response challenge = client.post("/api/auth/challenges", Map.of("login", login, "telegramHint", "@" + login));
        assertEquals(200, challenge.status());
        assertFalse(challenge.data().has("code"));
        String start = URI.create(challenge.data().path("botStartUrl").asText()).getRawQuery().substring(6);
        Map<String, Object> update = update(identity, login, start);
        assertEquals(403, webhook(update, "wrong-secret").status());
        assertEquals(403, webhook(update, null).status());
        assertNull(telegram.codes.get(8000000000L + identity));
        assertEquals(200, webhook(update, WEBHOOK).status());
        String path = "/api/auth/challenges/" + challenge.data().path("id").asText() + "/verify";
        assertEquals(200, client.post(path, Map.of("code", telegram.codes.get(8000000000L + identity))).status());
        client.refreshCsrf();
        Response replay = client.post(path, Map.of("code", telegram.codes.get(8000000000L + identity)));
        assertEquals(409, replay.status());
        assertEquals("ALREADY_USED", replay.data().path("code").asText());
    }

    @Test
    void failedCodeAttemptsCannotBeRolledBackByHttpErrors() throws Exception {
        Client client = client();
        int identity = IDENTITIES.incrementAndGet();
        String login = "user" + identity;
        var challenge = client.post("/api/auth/challenges", Map.of("login", login, "telegramHint", "@" + login)).data();
        String start = URI.create(challenge.path("botStartUrl").asText()).getRawQuery().substring(6);
        webhook(update(identity, login, start), WEBHOOK);
        String path = "/api/auth/challenges/" + challenge.path("id").asText() + "/verify";
        for (int index = 0; index < 5; index++) {
            assertEquals(401, client.post(path, Map.of("code", "000000")).status());
        }
        Response locked = client.post(path, Map.of("code", telegram.codes.get(8000000000L + identity)));
        assertEquals(429, locked.status());
        assertEquals("ATTEMPTS_EXHAUSTED", locked.data().path("code").asText());
    }

    @Test
    void friendshipNeedsAcceptanceAndDoesNotAutomaticallyGrantOwnership() throws Exception {
        Client owner = registered();
        Client friend = registered();
        Client third = registered();
        String list = createList(owner, null);
        String invite = owner.post("/api/friends/invitations", null).data().path("token").asText();
        assertEquals(401, client().post("/api/friends/invitations/" + invite + "/accept", null).status());
        assertEquals(200, friend.post("/api/friends/invitations/" + invite + "/accept", null).status());
        assertEquals(1, owner.get("/api/friends").data().size());
        assertEquals(403, friend.get("/api/lists/" + list).status());
        String friendId = friend.get("/api/session").data().path("user").path("id").asText();
        assertEquals(200, owner.send("PUT", "/api/lists/" + list + "/owners/" + friendId, null, true).status());
        assertEquals(200, friend.post("/api/lists/" + list + "/items",
                Map.of("kind", "TEXT", "description", "Общее желание")).status());
        assertEquals(409, owner.post("/api/lists/" + list + "/owner-invitations", null).status());
        assertEquals(403, third.get("/api/lists/" + list).status());
    }

    @Test
    void ownerInvitationMakesFriendshipOptionalAndRequiresAcceptance() throws Exception {
        for (boolean addAsFriend : new boolean[]{false, true}) {
            Client owner = registered();
            Client invited = registered();
            String list = createList(owner, null);
            String token = owner.post("/api/lists/" + list + "/owner-invitations",
                    Map.of("addAsFriend", addAsFriend)).data().path("token").asText();
            String path = "/api/owner-invitations/" + token;
            assertEquals(401, client().get(path).status());
            Response preview = invited.get(path);
            assertEquals(200, preview.status(), preview.text());
            assertEquals(addAsFriend, preview.data().path("addAsFriend").asBoolean());
            assertEquals(0, owner.get("/api/friends").data().size());
            assertEquals(200, invited.post(path + "/accept", null).status());
            assertEquals(200, invited.get("/api/lists/" + list).status());
            assertEquals(addAsFriend ? 1 : 0, owner.get("/api/friends").data().size());
            assertEquals(addAsFriend ? 1 : 0, invited.get("/api/friends").data().size());
            assertEquals(409, invited.post(path + "/accept", null).status());
            assertEquals(addAsFriend ? 1 : 0, owner.get("/api/friends").data().size());
        }
    }

    @Test
    void loginConflictsAreReportedBeforeCodeAndReturningUserNeedsNoBotStart() throws Exception {
        Client owner = registered();
        String login = owner.get("/api/session").data().path("user").path("login").asText();
        Client browser = client();
        Response conflict = browser.post("/api/auth/challenges",
                Map.of("login", login, "telegramHint", "someone_else"));
        assertEquals(409, conflict.status(), conflict.text());
        assertEquals("LOGIN_TAKEN", conflict.data().path("code").asText());
        Response mismatch = browser.post("/api/auth/challenges",
                Map.of("login", "different_login", "telegramHint", login));
        assertEquals("LOGIN_MISMATCH", mismatch.data().path("code").asText());
        Response challenge = browser.post("/api/auth/challenges",
                Map.of("login", login, "telegramHint", login.toUpperCase(java.util.Locale.ROOT)));
        assertEquals(200, challenge.status(), challenge.text());
        assertTrue(challenge.data().path("codeSent").asBoolean());
        long telegramId = 8000000000L + Integer.parseInt(login.substring(4));
        Response verified = browser.post("/api/auth/challenges/" + challenge.data().path("id").asText() + "/verify",
                Map.of("code", telegram.codes.get(telegramId)));
        assertEquals(200, verified.status(), verified.text());
    }

    @Test
    void expiredOwnerInvitationNeverCreatesFriendship() throws Exception {
        Client owner = registered();
        Client invited = registered();
        String list = createList(owner, null);
        String token = owner.post("/api/lists/" + list + "/owner-invitations",
                Map.of("addAsFriend", true)).data().path("token").asText();
        clock.now.updateAndGet(now -> now.plus(Duration.ofHours(24)));
        Response result = invited.post("/api/owner-invitations/" + token + "/accept", null);
        assertEquals(410, result.status(), result.text());
        assertEquals(0, owner.get("/api/friends").data().size());
        assertEquals(0, invited.get("/api/friends").data().size());
        assertEquals(403, invited.get("/api/lists/" + list).status());
    }

    @Test
    void renamedTelegramHandleRequiresTrustedPrivateBotUpdateAndKeepsAccountIdentity() throws Exception {
        Client owner = registered();
        JsonNode user = owner.get("/api/session").data().path("user");
        String login = user.path("login").asText();
        int identity = Integer.parseInt(login.substring(4));
        String renamed = "renamed" + identity;
        Client browser = client();
        Map<String, Object> start = update(identity, renamed, "");
        assertEquals(403, webhook(start, "wrong_secret").status());
        assertEquals(409, browser.post("/api/auth/challenges",
                Map.of("login", login, "telegramHint", renamed)).status());
        assertEquals(200, webhook(start, WEBHOOK).status());
        Response challenge = browser.post("/api/auth/challenges",
                Map.of("login", login, "telegramHint", renamed));
        assertEquals(200, challenge.status(), challenge.text());
        assertTrue(challenge.data().path("codeSent").asBoolean());
        Response verified = browser.post("/api/auth/challenges/" + challenge.data().path("id").asText() + "/verify",
                Map.of("code", telegram.codes.get(8000000000L + identity)));
        assertEquals(200, verified.status(), verified.text());
        assertEquals(user.path("id").asText(), browser.get("/api/session").data().path("user").path("id").asText());
    }

    @Test
    void legacyAccountWithoutHandleRejectsOtherUsernameBeforeCreatingChallenge() throws Exception {
        Client owner = registered();
        JsonNode user = owner.get("/api/session").data().path("user");
        String login = user.path("login").asText();
        database.jdbc.update("UPDATE ws_account SET telegram_username=NULL WHERE id=?", user.path("id").asText());
        int attempts = database.jdbc.queryForObject(
                "SELECT COUNT(*) FROM ws_login_attempt WHERE login=?", Integer.class, login);
        Response conflict = client().post("/api/auth/challenges",
                Map.of("login", login, "telegramHint", "@another_person"));
        assertEquals(409, conflict.status(), conflict.text());
        assertEquals("LOGIN_TAKEN", conflict.data().path("code").asText());
        assertEquals(attempts, database.jdbc.queryForObject(
                "SELECT COUNT(*) FROM ws_login_attempt WHERE login=?", Integer.class, login));

        int identity = Integer.parseInt(login.substring(4));
        assertEquals(200, webhook(update(identity, login, ""), WEBHOOK).status());
        Response restored = client().post("/api/auth/challenges",
                Map.of("login", login, "telegramHint", login));
        assertEquals(200, restored.status(), restored.text());
        assertTrue(restored.data().path("codeSent").asBoolean());
    }

    @Test
    void expiredListsRemainWithOwnersButDisappearFromSharedProfile() throws Exception {
        Client owner = registered();
        String list = createList(owner, "2030-01-10");
        String share = owner.post("/api/lists/" + list + "/share", null).data().path("token").asText();
        String profile = owner.post("/api/profile/share", null).data().path("token").asText();
        assertEquals(1, client().get("/api/public/profiles/" + profile).data().path("total").asInt());
        clock.now.set(Instant.parse("2030-01-10T21:00:00Z"));

        assertEquals("ARCHIVED", owner.get("/api/lists/" + list).data().path("state").asText());
        assertEquals(410, client().get("/api/public/lists/" + share).status());
        assertEquals(0, client().get("/api/public/profiles/" + profile).data().path("total").asInt());
        assertEquals(409, owner.post("/api/lists/" + list + "/items",
                Map.of("kind", "TEXT", "description", "Позднее желание")).status());
    }

    @Test
    void logoutRevokesOwnerSessionWithoutDeletingIndependentGuestCookie() throws Exception {
        Client owner = registered();
        String list = createList(owner, null);
        String share = owner.post("/api/lists/" + list + "/share", null).data().path("token").asText();
        String item = owner.post("/api/lists/" + list + "/items",
                Map.of("kind", "TEXT", "description", "Подарок")).data().path("id").asText();
        Client guest = client();
        guest.post("/api/guest/session", Map.of("displayName", "Катя"));
        guest.post("/api/guest/reservations/" + share + "/" + item, null);
        register(guest);
        assertEquals(200, guest.post("/api/auth/logout", null).status());
        guest.refreshCsrf();

        assertFalse(guest.get("/api/session").data().path("authenticated").asBoolean());
        assertEquals(401, guest.get("/api/lists").status());
        assertEquals(1, guest.get("/api/guest/reservations/" + share).data().size());
    }

    private String createList(Client client, String expires) throws Exception {
        Map<String, Object> body = new java.util.HashMap<>();
        body.put("title", "Наш праздник");
        body.put("zone", "Europe/Moscow");
        if (expires != null) {
            body.put("expiresOn", expires);
        }
        Response response = client.post("/api/lists", body);
        assertEquals(200, response.status(), response.text());
        return response.data().path("id").asText();
    }

    @Test
    void telegramButtonsCreateWishThroughAuthenticatedWebhookAndItAppearsInWebApi() throws Exception {
        Client owner = registered();
        String list = createList(owner, null);
        String login = owner.get("/api/session").data().path("user").path("login").asText();
        int identity = Integer.parseInt(login.substring(4));
        long telegramId = 8000000000L + identity;
        for (String text : new String[]{"Мои вишлисты", "choose", "Добавить желание",
                "Книга из Telegram", "https://ozon.ru/product/book", "1234,50", "Сохранить желание"}) {
            if (text.equals("choose")) {
                text = database.jdbc.queryForObject("SELECT label FROM ws_telegram_choice WHERE chat_id=? AND list_id=?",
                        String.class, telegramId, list);
            }
            var update = Map.<String, Object>of("update_id", 1_000_000 + IDENTITIES.incrementAndGet(),
                    "message", Map.of("text", text, "from", Map.of("id", telegramId, "username", login),
                            "chat", Map.of("id", telegramId, "type", "private")));
            assertEquals(403, webhook(update, "wrong-secret").status());
            Response handled = webhook(update, WEBHOOK);
            assertEquals(200, handled.status(), handled.text());
            assertTrue(handled.data().path("handled").asBoolean());
            assertEquals(200, webhook(update, WEBHOOK).status());
        }
        Response contents = owner.get("/api/lists/" + list + "/items");
        var products = contents.data().path("marketplaceGroups").path("OZON");
        assertEquals(1, products.size(), contents.text());
        assertEquals("Книга из Telegram", products.get(0).path("title").asText());
        assertEquals(1234.50, products.get(0).path("price").asDouble());
    }

    @Test
    void telegramRegistrationSharedLinkAndCallbackBookingWorkThroughSignedWebhookAndWebsiteLogin() throws Exception {
        Client owner = registered();
        String list = createList(owner, null);
        var gift = owner.post("/api/lists/" + list + "/items", Map.of("kind", "TEXT", "description", "Книга для друга"));
        String item = gift.data().path("id").asText();
        Response share = owner.post("/api/lists/" + list + "/telegram-share", Map.of());
        assertEquals(200, share.status(), share.text());
        assertTrue(share.data().path("url").asText().startsWith("https://t.me/wishlist_tests_bot?start=wl_"));
        assertEquals(401, client().post("/api/lists/" + list + "/telegram-share", Map.of()).status());
        assertEquals(403, registered().post("/api/lists/" + list + "/telegram-share", Map.of()).status());
        int identity = IDENTITIES.incrementAndGet();
        long chat = 9000000000L + identity;
        String login = "botuser" + identity;
        String start = "/start " + URI.create(share.data().path("url").asText()).getRawQuery().substring(6);
        for (String text : new String[]{start, login}) {
            var message = Map.<String, Object>of("update_id", 2_000_000 + IDENTITIES.incrementAndGet(), "message", Map.of(
                    "text", text, "from", Map.of("id", chat, "username", login), "chat", Map.of("id", chat, "type", "private")));
            assertEquals(403, webhook(message, "wrong-secret").status());
            assertEquals(200, webhook(message, WEBHOOK).status());
        }
        Client browser = client();
        Response challenge = browser.post("/api/auth/challenges", Map.of("login", login, "telegramHint", "@" + login));
        assertEquals(200, challenge.status(), challenge.text());
        assertTrue(challenge.data().path("codeSent").asBoolean());
        assertEquals(200, browser.post("/api/auth/challenges/" + challenge.data().path("id").asText() + "/verify",
                Map.of("code", telegram.codes.get(chat))).status());
        long callbackUpdate = 2_000_000 + IDENTITIES.incrementAndGet();
        var callback = Map.<String, Object>of("update_id", callbackUpdate, "callback_query", Map.of(
                "id", "callback" + callbackUpdate, "from", Map.of("id", chat, "username", login),
                "message", Map.of("chat", Map.of("id", chat, "type", "private")), "data", "book:" + item));
        assertEquals(403, webhook(callback, "wrong-secret").status());
        assertTrue(webhook(callback, WEBHOOK).data().path("handled").asBoolean());
        assertEquals(200, webhook(callback, WEBHOOK).status());
        assertTrue(owner.get("/api/lists/" + list + "/reservations").data().get(0).path("reserved").asBoolean());
        String token = URI.create(share.data().path("url").asText()).getRawQuery().substring("start=wl_".length());
        assertEquals(0, client().get("/api/public/lists/" + token + "/items").data().path("textWishes").size());
    }

    @Test
    void botCreatesListAndCoownerAcceptsInvitationThroughWebhookThenAddsWish() throws Exception {
        Client owner = registered();
        String login = owner.get("/api/session").data().path("user").path("login").asText();
        long ownerChat = 8000000000L + Integer.parseInt(login.substring(4));
        for (String text : new String[]{"Новый список желаний", "Создано в боте", "2030-12-25", "2030-12-26", "Asia/Novosibirsk", "Создать вишлист"}) {
            botMessage(ownerChat, login, text);
        }
        var list = owner.get("/api/lists").data().path("items").get(0);
        String id = list.path("id").asText();
        assertEquals("Создано в боте", list.path("title").asText());
        assertEquals("2030-12-25", list.path("occasionDate").asText());
        assertEquals("2030-12-26", list.path("expiresOn").asText());
        assertEquals("Asia/Novosibirsk", list.path("zone").asText());
        botMessage(ownerChat, login, "Добавить владельца");
        botMessage(ownerChat, login, "Нет, только совладелец");
        String token = database.jdbc.queryForObject("SELECT token FROM ws_invitation WHERE list_id=?", String.class, id);
        Client recipient = registered();
        String otherLogin = recipient.get("/api/session").data().path("user").path("login").asText();
        long recipientChat = 8000000000L + Integer.parseInt(otherLogin.substring(4));
        botMessage(recipientChat, otherLogin, "/start ow_" + token);
        assertEquals(403, recipient.get("/api/lists/" + id).status());
        var callback = Map.<String, Object>of("update_id", 3_000_000 + IDENTITIES.incrementAndGet(),
                "callback_query", Map.of("id", "owner-callback-" + IDENTITIES.incrementAndGet(),
                        "from", Map.of("id", recipientChat, "username", otherLogin),
                        "message", Map.of("chat", Map.of("id", recipientChat, "type", "private")), "data", "owner:" + token));
        assertEquals(403, webhook(callback, "wrong-secret").status());
        assertTrue(webhook(callback, WEBHOOK).data().path("handled").asBoolean());
        assertEquals(200, webhook(callback, WEBHOOK).status());
        assertEquals(2, recipient.get("/api/lists/" + id).data().path("owners").size());
        for (String text : new String[]{"Добавить желание", "Подарок от совладельца", "Без ссылки", "Без цены", "Сохранить желание"}) {
            botMessage(recipientChat, otherLogin, text);
        }
        assertEquals("Подарок от совладельца", owner.get("/api/lists/" + id + "/items").data().path("textWishes").get(0).path("text").asText());
    }

    @Test
    void otpTokensWithReservedLookingPrefixesStillReachAuthentication() throws Exception {
        for (String prefix : new String[]{"wl_", "ow_"}) {
            Client browser = client();
            int identity = IDENTITIES.incrementAndGet();
            String login = "user" + identity;
            var challenge = browser.post("/api/auth/challenges", Map.of("login", login, "telegramHint", "@" + login));
            assertEquals(200, challenge.status(), challenge.text());
            String token = prefix + "a".repeat(40);
            database.jdbc.update("UPDATE ws_login_attempt SET start_token=? WHERE id=?", token, challenge.data().path("id").asText());
            assertTrue(webhook(update(identity, login, token), WEBHOOK).data().path("handled").asBoolean());
            assertEquals(200, browser.post("/api/auth/challenges/" + challenge.data().path("id").asText() + "/verify",
                    Map.of("code", telegram.codes.get(8000000000L + identity))).status());
        }
    }

    private void botMessage(long chat, String username, String text) throws Exception {
        var update = Map.<String, Object>of("update_id", 3_000_000 + IDENTITIES.incrementAndGet(), "message", Map.of(
                "text", text, "from", Map.of("id", chat, "username", username), "chat", Map.of("id", chat, "type", "private")));
        assertEquals(403, webhook(update, "wrong-secret").status());
        var response = webhook(update, WEBHOOK);
        assertEquals(200, response.status(), response.text());
        assertTrue(response.data().path("handled").asBoolean());
        assertEquals(200, webhook(update, WEBHOOK).status());
    }

    private Client registered() throws Exception {
        Client client = client();
        register(client);
        return client;
    }

    private void register(Client client) throws Exception {
        int identity = IDENTITIES.incrementAndGet();
        String login = "user" + identity;
        Response challenge = client.post("/api/auth/challenges", Map.of("login", login, "telegramHint", "@" + login));
        assertEquals(200, challenge.status(), challenge.text());
        String start = URI.create(challenge.data().path("botStartUrl").asText()).getRawQuery().substring(6);
        assertEquals(200, webhook(update(identity, login, start), WEBHOOK).status());
        Response verified = client.post("/api/auth/challenges/" + challenge.data().path("id").asText() + "/verify",
                Map.of("code", telegram.codes.get(8000000000L + identity)));
        assertEquals(200, verified.status(), verified.text());
        client.refreshCsrf();
    }

    private Map<String, Object> update(int identity, String username, String start) {
        long telegramId = 8000000000L + identity;
        return Map.of("update_id", identity, "message", Map.of(
                "text", "/start " + start,
                "from", Map.of("id", telegramId, "username", username, "first_name", "Test"),
                "chat", Map.of("id", telegramId, "type", "private")
        ));
    }

    private Response webhook(Map<String, Object> update, String secret) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base() + "/api/telegram/webhook"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(update)));
        if (secret != null) {
            builder.header("X-Telegram-Bot-Api-Secret-Token", secret);
        }
        return response(HttpClient.newHttpClient().send(builder.build(), HttpResponse.BodyHandlers.ofString()));
    }

    private Client client() throws Exception {
        Client client = new Client();
        client.refreshCsrf();
        return client;
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private Response response(HttpResponse<String> response) {
        return new Response(response.statusCode(), json.readTree(response.body().isBlank() ? "{}" : response.body()),
                response.body(), response.headers());
    }

    private final class Client {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies)
                .connectTimeout(Duration.ofSeconds(5)).build();
        private String csrf;

        void refreshCsrf() throws Exception {
            Response session = get("/api/session");
            assertEquals(200, session.status(), session.text());
            csrf = session.data().path("csrfToken").asText();
        }

        Response get(String path) throws Exception {
            return send("GET", path, null, false);
        }

        Response post(String path, Object body) throws Exception {
            return send("POST", path, body, true);
        }

        Response send(String method, String path, Object body, boolean withCsrf) throws Exception {
            var builder = HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json");
            if (withCsrf && csrf != null) {
                builder.header("X-CSRF-TOKEN", csrf);
            }
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            return response(http.send(builder.build(), HttpResponse.BodyHandlers.ofString()));
        }
    }

    private record Response(int status, JsonNode data, String text, java.net.http.HttpHeaders headers) {}

    @TestConfiguration
    static class Support {
        @Bean
        @Primary
        RecordingMessages recordingMessages() {
            return new RecordingMessages();
        }

        @Bean
        @Primary
        RecordingSender recordingSender() {
            return new RecordingSender();
        }

        @Bean
        @Primary
        AdjustableClock adjustableClock() {
            return new AdjustableClock();
        }
    }

    static final class RecordingMessages implements TelegramMessenger {
        final java.util.List<TextMessage> messages = new java.util.concurrent.CopyOnWriteArrayList<>();
        public void sendText(long chatId, String text) { messages.add(new TextMessage(chatId, text)); }
        public void answerCallback(String callbackId, String text) { }
    }

    record TextMessage(long chat, String text) {}

    static final class RecordingSender implements MessageSender {
        final Map<Long, String> codes = new ConcurrentHashMap<>();
        private final AtomicInteger sequence = new AtomicInteger(500000);

        @Override
        public void sendCode(long chatId, String code) {
            codes.put(chatId, code);
        }
    }

    static final class AdjustableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2030-01-10T12:00:00Z"));

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new Clock() {
                @Override
                public ZoneId getZone() {
                    return zone;
                }

                @Override
                public Clock withZone(ZoneId other) {
                    return AdjustableClock.this.withZone(other);
                }

                @Override
                public Instant instant() {
                    return now.get();
                }
            };
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }
}

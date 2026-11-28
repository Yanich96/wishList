package ru.wishlist.web;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import ru.wishlist.ServerApplication;
import ru.wishlist.contract.TelegramAuthService.MessageSender;

import static org.junit.jupiter.api.Assertions.*;

class ServerRestartTest {
    @TempDir
    Path directory;

    @Test
    void databaseLoginSessionAndGuestCookieSurviveFullServerRestart() throws Exception {
        Client owner = new Client();
        Client guest = new Client();
        String list;
        String share;
        String item;
        try (var application = start()) {
            String base = base(application);
            owner.base = base;
            guest.base = base;
            owner.csrf();
            JsonNode challenge = owner.call("POST", "/api/auth/challenges",
                    Map.of("login", "restart_user", "telegramHint", "@restart_user"));
            String token = URI.create(challenge.path("botStartUrl").asText()).getRawQuery().substring(6);
            owner.raw("POST", "/api/telegram/webhook", Map.of("update_id", 1, "message", Map.of(
                    "text", "/start " + token,
                    "from", Map.of("id", 8000000099L, "username", "restart_user"),
                    "chat", Map.of("id", 8000000099L, "type", "private")
            )), "restart_test_webhook_secret_32_characters");
            String code = application.getBean(RestartSender.class).code.get();
            owner.call("POST", "/api/auth/challenges/" + challenge.path("id").asText() + "/verify",
                    Map.of("code", code));
            owner.csrf();
            list = owner.call("POST", "/api/lists", Map.of("title", "Сохрани меня", "zone", "Europe/Moscow"))
                    .path("id").asText();
            item = owner.call("POST", "/api/lists/" + list + "/items",
                    Map.of("kind", "TEXT", "description", "Подарок после перезапуска")).path("id").asText();
            share = owner.call("POST", "/api/lists/" + list + "/share", null).path("token").asText();
            guest.csrf();
            guest.call("POST", "/api/guest/session", Map.of("displayName", "Катя"));
            guest.call("POST", "/api/guest/reservations/" + share + "/" + item, null);
        }
        try (var restarted = start()) {
            owner.base = base(restarted);
            guest.base = base(restarted);
            JsonNode session = owner.call("GET", "/api/session", null);
            assertTrue(session.path("authenticated").asBoolean());
            assertEquals("Сохрани меня", owner.call("GET", "/api/lists/" + list, null).path("title").asText());
            assertEquals(item, guest.call("GET", "/api/guest/reservations/" + share, null).get(0).path("id").asText());
            assertTrue(guest.call("GET", "/api/public/lists/" + share + "/items", null).path("textWishes").isEmpty());
            var deliveries = new java.util.ArrayList<String>();
            new ru.wishlist.persistence.TelegramOutbox(
                    restarted.getBean(ru.wishlist.persistence.Database.class), java.time.Clock.systemUTC(),
                    (chat, text) -> deliveries.add(text)).drain();
            assertEquals(1, deliveries.size(), "Pending notification must survive a full server restart");
            assertTrue(deliveries.getFirst().contains("Подарок после перезапуска"));
            guest.csrf();
            guest.call("DELETE", "/api/guest/reservations/" + share + "/" + item, null);
            assertEquals(1, guest.call("GET", "/api/public/lists/" + share + "/items", null).path("textWishes").size());
        }
    }

    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(ServerApplication.class, Support.class).run(
                "--server.port=0",
                "--spring.datasource.url=jdbc:h2:file:" + directory.resolve("service") + ";DB_CLOSE_ON_EXIT=FALSE",
                "--wishlist.telegram.enabled=true",
                "--wishlist.telegram.worker-enabled=false",
                "--wishlist.telegram.bot-token=12345:restart_test",
                "--wishlist.telegram.bot-username=wishlist_restart_bot",
                "--wishlist.telegram.webhook-secret=restart_test_webhook_secret_32_characters",
                "--wishlist.otp-secret=restart_test_persistent_otp_secret_32_chars",
                "--spring.main.banner-mode=off"
        );
    }

    private String base(ConfigurableApplicationContext context) {
        return "http://127.0.0.1:" + context.getEnvironment().getProperty("local.server.port");
    }

    @TestConfiguration
    static class Support {
        @Bean
        @Primary
        RestartSender restartSender() {
            return new RestartSender();
        }
    }

    static class RestartSender implements MessageSender {
        final AtomicReference<String> code = new AtomicReference<>();

        @Override
        public void sendCode(long chatId, String code) {
            this.code.set(code);
        }
    }

    static class Client {
        final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();
        final JsonMapper json = new JsonMapper();
        String base;
        String csrf;

        void csrf() throws Exception {
            csrf = call("GET", "/api/session", null).path("csrfToken").asText();
        }

        JsonNode call(String method, String path, Object body) throws Exception {
            return raw(method, path, body, null);
        }

        JsonNode raw(String method, String path, Object body, String webhookSecret) throws Exception {
            var request = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
            if (csrf != null) {
                request.header("X-CSRF-TOKEN", csrf);
            }
            if (webhookSecret != null) {
                request.header("X-Telegram-Bot-Api-Secret-Token", webhookSecret);
            }
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            return json.readTree(response.body().isBlank() ? "{}" : response.body());
        }
    }
}

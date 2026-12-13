package ru.wishlist.web;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class TelegramSenderTest {
    @Test
    void sendsExpectedTelegramJsonToHttpTransport() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            var sender = new TelegramSender(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/send"));
            sender.sendCode(8000000001L, "123456");
            var json = new JsonMapper().readTree(body.get());
            assertEquals(8000000001L, json.path("chat_id").asLong());
            assertTrue(json.path("text").asText().contains("123456"));
            assertFalse(json.has("parse_mode"), "User-provided text must not be interpreted as Telegram markup");
            sender.sendText(8000000001L, "Свободно: <b>Книга</b>");
            var message = new JsonMapper().readTree(body.get());
            assertEquals("Свободно: <b>Книга</b>", message.path("text").asText());
            assertTrue(message.path("link_preview_options").path("is_disabled").asBoolean());
            sender.sendKeyboard(8000000001L, "Выберите список", java.util.List.of(java.util.List.of("Мои вишлисты")));
            var keyboard = new JsonMapper().readTree(body.get());
            assertEquals("Мои вишлисты", keyboard.path("reply_markup").path("keyboard").get(0).get(0).path("text").asText());
            assertTrue(keyboard.path("reply_markup").path("resize_keyboard").asBoolean());
            assertFalse(keyboard.has("parse_mode"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void telegramOkFalseIsNotTreatedAsSuccessfulDelivery() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send", exchange -> {
            byte[] reply = "{\"ok\":false}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            var sender = new TelegramSender(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/send"));
            assertThrows(IllegalStateException.class, () -> sender.sendCode(8000000001L, "123456"));
        } finally {
            server.stop(0);
        }
    }
}

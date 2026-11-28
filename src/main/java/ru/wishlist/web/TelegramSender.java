package ru.wishlist.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import tools.jackson.databind.json.JsonMapper;

import ru.wishlist.contract.TelegramAuthService.MessageSender;
import ru.wishlist.contract.TelegramMessenger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TelegramSender implements MessageSender, TelegramMessenger {
    private static final Logger LOG = LoggerFactory.getLogger(TelegramSender.class);
    private final HttpClient client;
    private final URI endpoint;
    private final JsonMapper json = new JsonMapper();

    public TelegramSender(String botToken) {
        this(URI.create("https://api.telegram.org/bot" + botToken + "/sendMessage"));
    }

    // Package scope permits a local mock HTTP server in adapter tests.
    TelegramSender(URI endpoint) {
        this.endpoint = endpoint;
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override
    public void sendCode(long chatId, String code) {
        sendText(chatId, "Код входа в Wishlist: " + code + ". Действует 5 минут. Никому не сообщайте код.");
    }

    @Override
    public void sendText(long chatId, String text) {
        String body = json.writeValueAsString(Map.of(
                "chat_id", chatId,
                "text", text,
                "link_preview_options", Map.of("is_disabled", true)
        ));
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200 || !json.readTree(response.body()).path("ok").asBoolean(false)) {
                LOG.warn("telegram_transport result=rejected http_status={}", response.statusCode());
                throw new IllegalStateException("Telegram delivery was rejected");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Telegram delivery was interrupted");
        } catch (java.io.IOException exception) {
            LOG.warn("telegram_transport result=unavailable error_type={}", exception.getClass().getSimpleName());
            // Do not put a request URL containing the bot token into logs or exceptions.
            throw new IllegalStateException("Telegram delivery is unavailable");
        }
    }
}

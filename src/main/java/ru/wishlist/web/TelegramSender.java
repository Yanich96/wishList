package ru.wishlist.web;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.LinkedHashMap;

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
        sendKeyboard(chatId, "Код входа в Wishlist: " + code + ". Действует 5 минут. Никому не сообщайте код.",
                List.of(List.of("Мои вишлисты"), List.of("Новый список желаний"), List.of("Списки пожеланий друзей")));
    }

    @Override
    public void sendText(long chatId, String text) {
        send(chatId, text, null);
    }

    @Override
    public void sendKeyboard(long chatId, String text, List<List<String>> keyboard) {
        send(chatId, text, keyboard);
    }

    @Override
    public void sendInlineKeyboard(long chatId, String text, List<List<Button>> keyboard) {
        var rows = keyboard.stream().map(row -> row.stream().map(button -> {
            var value = new LinkedHashMap<String, Object>();
            value.put("text", button.text());
            if (button.url() != null) value.put("url", button.url());
            else value.put("callback_data", button.callbackData());
            return value;
        }).toList()).toList();
        deliver(endpoint, Map.of("chat_id", chatId, "text", text,
                "link_preview_options", Map.of("is_disabled", true),
                "reply_markup", Map.of("inline_keyboard", rows)));
    }

    @Override
    public void answerCallback(String callbackId, String text) {
        deliver(endpoint.resolve("answerCallbackQuery"), Map.of("callback_query_id", callbackId, "text", text));
    }

    private void send(long chatId, String text, List<List<String>> keyboard) {
        var payload = new LinkedHashMap<String, Object>(Map.of(
                "chat_id", chatId,
                "text", text,
                "link_preview_options", Map.of("is_disabled", true)
        ));
        if (keyboard != null) {
            payload.put("reply_markup", Map.of(
                    "keyboard", keyboard.stream().map(row -> row.stream().map(label -> Map.of("text", label)).toList()).toList(),
                    "resize_keyboard", true, "is_persistent", true));
        }
        deliver(endpoint, payload);
    }

    private void deliver(URI target, Map<String, Object> payload) {
        String body = json.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 400 && target.getPath().endsWith("/answerCallbackQuery")) {
                String description = json.readTree(response.body()).path("description").asText("");
                if (description.contains("query is too old") || description.contains("query ID is invalid")) {
                    return; // An expired spinner acknowledgement must not retry forever after downtime.
                }
            }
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

package ru.wishlist.web;

import java.net.URI;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PublicSiteApi {
    private final String baseUrl;
    private final String botUrl;

    public PublicSiteApi(@Value("${wishlist.public-base-url:}") String configuredBaseUrl,
                         @Value("${wishlist.telegram.bot-username}") String botUsername,
                         @Value("${wishlist.telegram.enabled}") boolean enabled) {
        baseUrl = publicOrigin(configuredBaseUrl);
        botUrl = enabled ? "https://t.me/" + botUsername : "";
    }

    @GetMapping("/api/public/site")
    public Map<String, String> site() {
        // Only public addresses are exposed. Bot credentials and local TLS paths stay private.
        return Map.of("baseUrl", baseUrl, "telegramBotUrl", botUrl);
    }

    private static String publicOrigin(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(value.strip());
            String host = uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null
                    || host.equalsIgnoreCase("localhost") || host.endsWith(".localhost")
                    || host.startsWith("127.") || host.equals("[::1]")
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                    || uri.getPort() > 65535) {
                throw new IllegalArgumentException();
            }
            return "https://" + uri.getRawAuthority();
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("PUBLIC_BASE_URL must be a public HTTPS origin without a path, query or credentials");
        }
    }
}

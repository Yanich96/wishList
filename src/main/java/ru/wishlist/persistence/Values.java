package ru.wishlist.persistence;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.WishlistService.Marketplace;

import static ru.wishlist.contract.DomainException.Code.*;

final class Values {
    private static final SecureRandom RANDOM = new SecureRandom();

    private Values() {}

    static String id(UUID id) {
        return id == null ? null : id.toString();
    }

    static void authenticated(UUID actor) {
        if (actor == null) {
            throw new DomainException(FORBIDDEN);
        }
    }

    static String text(String value, int maximum) {
        if (value == null || value.isBlank() || value.strip().length() > maximum) {
            throw new DomainException(VALIDATION);
        }
        return value.strip();
    }

    static BigDecimal price(BigDecimal value) {
        if (value == null) {
            return null;
        }
        if (value.signum() < 0 || value.stripTrailingZeros().scale() > 2
                || value.compareTo(new BigDecimal("9999999999.99")) > 0) {
            throw new DomainException(VALIDATION);
        }
        return value.setScale(2);
    }

    static void expiration(LocalDate date, ZoneId zone, Clock clock) {
        if (zone == null || (date != null && (date.isBefore(LocalDate.now(clock.withZone(zone)))
                || date.equals(LocalDate.MAX)))) {
            throw new DomainException(VALIDATION);
        }
    }

    static void page(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new DomainException(VALIDATION);
        }
    }

    static Marketplace marketplace(URI url) {
        if (url == null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                || url.getUserInfo() != null || url.toString().length() > 2048) {
            throw new DomainException(VALIDATION);
        }
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("www.")) {
            host = host.substring(4);
        }
        return switch (host) {
            case "ozon.ru" -> Marketplace.OZON;
            case "wildberries.ru" -> Marketplace.WILDBERRIES;
            case "market.yandex.ru" -> Marketplace.YANDEX_MARKET;
            case "aliexpress.ru", "aliexpress.com" -> Marketplace.ALIEXPRESS;
            default -> Marketplace.OTHER;
        };
    }

    static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String tokenHash(String token) {
        if (token == null) {
            throw new DomainException(FORBIDDEN);
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}

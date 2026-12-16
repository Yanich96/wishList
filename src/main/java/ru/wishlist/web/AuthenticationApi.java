package ru.wishlist.web;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.session.SessionAuthenticationStrategy;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import ru.wishlist.contract.DomainException;
import ru.wishlist.contract.TelegramAuthService.*;
import ru.wishlist.persistence.JdbcTelegramAuthentication;
import ru.wishlist.persistence.JdbcWishlists;
import ru.wishlist.persistence.TelegramWishlistBot;

@RestController
public class AuthenticationApi {
    private final JdbcTelegramAuthentication auth;
    private final JdbcWishlists wishlists;
    private final GuestCookies guests;
    private final SessionAuthenticationStrategy sessions;
    private final SecurityContextRepository contexts;
    private final boolean enabled;
    private final String webhookSecret;
    private final TelegramWishlistBot bot;

    public AuthenticationApi(
            JdbcTelegramAuthentication auth, JdbcWishlists wishlists, GuestCookies guests, TelegramWishlistBot bot,
            SessionAuthenticationStrategy sessions, SecurityContextRepository contexts,
            @Value("${wishlist.telegram.enabled}") boolean enabled,
            @Value("${wishlist.telegram.webhook-secret}") String webhookSecret
    ) {
        this.auth = auth;
        this.wishlists = wishlists;
        this.guests = guests;
        this.sessions = sessions;
        this.contexts = contexts;
        this.enabled = enabled;
        this.webhookSecret = webhookSecret;
        this.bot = bot;
    }

    @GetMapping("/api/health")
    public Map<String, Object> health() {
        return Map.of("service", "wishlist", "status", "UP", "telegramConfigured", enabled);
    }

    @GetMapping("/api/session")
    public Map<String, Object> session(
            CsrfToken csrf, Authentication authentication, HttpServletRequest request
    ) {
        UUID actor = actorOrNull(authentication);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("csrfToken", csrf.getToken());
        result.put("csrfHeader", csrf.getHeaderName());
        result.put("authenticated", actor != null);
        result.put("user", actor == null ? null : Map.of("id", actor, "login", auth.account(actor).login()));
        browserId(request);
        return result;
    }

    @PostMapping("/api/auth/challenges")
    public Challenge begin(@RequestBody LoginBody body, HttpServletRequest request) {
        if (!enabled) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "TELEGRAM_NOT_CONFIGURED");
        }
        return auth.begin(new LoginRequest(body.login(), body.telegramHint(), browserId(request)));
    }

    @PostMapping("/api/auth/challenges/{id}/resend")
    public void resend(@PathVariable UUID id, HttpServletRequest request) {
        auth.resend(id, browserId(request));
    }

    @PostMapping("/api/auth/challenges/{id}/verify")
    public Map<String, Object> verify(
            @PathVariable UUID id, @RequestBody CodeBody body,
            HttpServletRequest request, HttpServletResponse response
    ) {
        if (body.code() == null || body.code().length() > 32) {
            throw new DomainException(DomainException.Code.VALIDATION);
        }
        Account account = auth.verify(id, browserId(request), body.code());
        Authentication authentication = UsernamePasswordAuthenticationToken.authenticated(
                account.id().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        sessions.onAuthentication(authentication, request, response);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        String guest = guests.token(request);
        if (guest != null) {
            try {
                wishlists.attachGuestAccount(guest, account.id());
            } catch (DomainException exception) {
                guests.clear(response);
            }
        }
        return Map.of("id", account.id(), "login", account.login());
    }

    @PostMapping("/api/auth/logout")
    public void logout(HttpServletRequest request) {
        SecurityContextHolder.clearContext();
        var session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        // The independent guest cookie keeps management of the user's anonymous reservations.
    }

    @PostMapping("/api/telegram/webhook")
    public Map<String, Object> webhook(
            @RequestHeader(value = "X-Telegram-Bot-Api-Secret-Token", required = false) String secret,
            @RequestBody TelegramUpdate update
    ) {
        if (!enabled || secret == null || !MessageDigest.isEqual(
                webhookSecret.getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8)
        )) {
            throw new DomainException(DomainException.Code.FORBIDDEN);
        }
        TelegramCallback callback = update.callback_query();
        if (callback != null) {
            TelegramMessage origin = callback.message();
            if (callback.from() == null || origin == null || origin.chat() == null) {
                return Map.of("ok", true, "handled", false);
            }
            boolean privateChat = "private".equals(origin.chat().type());
            if (privateChat && callback.from().id() == origin.chat().id()) {
                auth.refreshTelegramUsername(secret, callback.from().id(), origin.chat().id(), callback.from().username());
            }
            boolean handled = bot.onCallback(update.update_id(), callback.from().id(), origin.chat().id(), privateChat,
                    callback.id(), callback.data());
            return Map.of("ok", true, "handled", handled);
        }
        TelegramMessage message = update.message();
        if (message == null || message.text() == null
                || message.from() == null || message.chat() == null) {
            return Map.of("ok", true, "handled", false);
        }
        if ("private".equals(message.chat().type()) && message.from().id() == message.chat().id()) {
            auth.refreshTelegramUsername(secret, message.from().id(), message.chat().id(), message.from().username());
        }
        // Namespaced links have a three-character prefix plus a 43-character token.
        // A plain 43-character OTP token can coincidentally start with "ow_" or "wl_".
        boolean listLink = message.text().matches("/start (?:wl_|ow_)[A-Za-z0-9_-]{43}");
        if (!message.text().startsWith("/start ") || listLink) {
            boolean handled = bot.onMessage(update.update_id(), message.from().id(), message.chat().id(),
                    "private".equals(message.chat().type()), message.from().username(), message.text());
            return Map.of("ok", true, "handled", handled);
        }
        try {
            auth.onBotStart(secret, new BotStart(update.update_id(), message.text().substring(7).strip(),
                    message.from().id(), message.chat().id(), message.from().username(),
                    "private".equals(message.chat().type())));
            return Map.of("ok", true, "handled", true);
        } catch (DomainException exception) {
            if (exception.code() == DomainException.Code.DELIVERY_FAILED) {
                throw exception;
            }
            // Telegram retries non-2xx updates. Permanent domain errors must be acknowledged.
            return Map.of("ok", true, "handled", false);
        }
    }

    static UUID actorOrNull(Authentication authentication) {
        return authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken ? null
                : UUID.fromString(authentication.getName());
    }

    static UUID actor(Authentication authentication) {
        UUID actor = actorOrNull(authentication);
        if (actor == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED");
        }
        return actor;
    }

    private String browserId(HttpServletRequest request) {
        var session = request.getSession();
        if (session.getAttribute("loginBrowser") == null) {
            session.setAttribute("loginBrowser", UUID.randomUUID().toString());
        }
        return (String) session.getAttribute("loginBrowser");
    }

    public record LoginBody(String login, String telegramHint) {}
    public record CodeBody(String code) {}

    // Telegram has additional fields which are unrelated to this integration.
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramUpdate(long update_id, TelegramMessage message, TelegramCallback callback_query) {}

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramCallback(String id, TelegramFrom from, TelegramMessage message, String data) {}

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramMessage(String text, TelegramFrom from, TelegramChat chat) {}

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramFrom(long id, String username) {}

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record TelegramChat(long id, String type) {}
}

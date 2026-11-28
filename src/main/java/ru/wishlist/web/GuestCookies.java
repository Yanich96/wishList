package ru.wishlist.web;

import java.time.Duration;
import java.util.Arrays;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public final class GuestCookies {
    private static final String NAME = "WISHLIST_GUEST";
    private final boolean secure;

    public GuestCookies(@Value("${server.servlet.session.cookie.secure}") boolean secure) {
        this.secure = secure;
    }

    public String token(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        return cookies == null ? null : Arrays.stream(cookies)
                .filter(cookie -> NAME.equals(cookie.getName()))
                .map(Cookie::getValue).findFirst().orElse(null);
    }

    public void save(HttpServletResponse response, String token) {
        cookie(response, token, Duration.ofDays(365));
    }

    public void clear(HttpServletResponse response) {
        cookie(response, "", Duration.ZERO);
    }

    private void cookie(HttpServletResponse response, String value, Duration lifetime) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(NAME, value)
                .httpOnly(true).secure(secure).sameSite("Lax").path("/").maxAge(lifetime).build().toString());
    }
}

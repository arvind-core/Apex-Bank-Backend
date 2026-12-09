package com.apexbank.modules.auth.api.security;

import java.time.Duration;
import org.springframework.http.ResponseCookie;

/** HTTP-only construction shared by the future login, refresh and logout endpoints. */
public final class RefreshTokenCookie {
    public static final String NAME = "apexbank_refresh_token";
    private static final String PATH = "/api/v1/auth";

    private RefreshTokenCookie() { }

    public static ResponseCookie issue(String token) {
        if (token == null || token.length() > 4096
                || !token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Invalid refresh cookie credential");
        }
        // Omit Max-Age, Expires and Domain for a host-only session cookie.
        return builder(token).build();
    }

    public static ResponseCookie clear() {
        return builder("").maxAge(Duration.ZERO).build();
    }

    private static ResponseCookie.ResponseCookieBuilder builder(String value) {
        return ResponseCookie.from(NAME, value)
                .secure(true).httpOnly(true).sameSite("Lax").path(PATH);
    }
}

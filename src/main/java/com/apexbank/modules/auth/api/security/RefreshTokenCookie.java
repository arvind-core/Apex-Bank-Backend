package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.Collections;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;

/** Refresh credential selection and cookie attributes for authentication HTTP routes. */
public final class RefreshTokenCookie {
    public static final String NAME = "apexbank_refresh_token";
    private static final String PATH = "/api/v1/auth";

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");

    private RefreshTokenCookie() { }

    public static ResponseCookie issue(String token) {
        if (!isCredential(token)) {
            throw new IllegalArgumentException("Invalid refresh cookie credential");
        }
        // Omit Max-Age, Expires and Domain for a host-only session cookie.
        return builder(token).build();
    }

    public static ResponseCookie clear() {
        return builder("").maxAge(Duration.ZERO).build();
    }

    public static String read(HttpServletRequest request) {
        String credential = null;
        // Read all field lines before a servlet cookie parser can discard malformed pairs.
        for (String field : Collections.list(request.getHeaders(HttpHeaders.COOKIE))) {
            if (field.indexOf(',') >= 0) {
                throw invalidCookie();
            }
            for (String crumb : field.split(";")) {
                String pair = crumb.strip();
                int equals = pair.indexOf('=');
                String name = equals < 0 ? pair : pair.substring(0, equals);
                if (!NAME.equals(name.strip())) {
                    continue;
                }
                if (credential != null || equals < 0 || !NAME.equals(name)) {
                    throw invalidCookie();
                }
                credential = pair.substring(equals + 1);
                if (!isCredential(credential)) {
                    throw invalidCookie();
                }
            }
        }
        return credential;
    }

    private static boolean isCredential(String token) {
        return token != null && token.length() <= 4096 && TOKEN.matcher(token).matches();
    }

    private static ApexBankException invalidCookie() {
        return new ApexBankException("INVALID_REFRESH_COOKIE", HttpStatus.BAD_REQUEST,
                "The refresh cookie is malformed or ambiguous.");
    }

    private static ResponseCookie.ResponseCookieBuilder builder(String value) {
        return ResponseCookie.from(NAME, value)
                .secure(true).httpOnly(true).sameSite("Lax").path(PATH);
    }
}

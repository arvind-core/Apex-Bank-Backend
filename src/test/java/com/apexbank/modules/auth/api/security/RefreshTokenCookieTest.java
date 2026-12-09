package com.apexbank.modules.auth.api.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RefreshTokenCookieTest {
    @Test
    void issuesHostOnlySecureSessionCookieWithoutPersistenceAttributes() {
        var cookie = RefreshTokenCookie.issue("test.header.signature");
        assertThat(cookie.getName()).isEqualTo("apexbank_refresh_token");
        assertThat(cookie.getValue()).isEqualTo("test.header.signature");
        assertThat(cookie.toString()).contains("Path=/api/v1/auth", "Secure", "HttpOnly", "SameSite=Lax")
                .doesNotContain("Domain=", "Max-Age=", "Expires=");
    }

    @Test
    void clearsSameCookieWithZeroMaxAgeAndMatchingSecurityScope() {
        var cookie = RefreshTokenCookie.clear();
        assertThat(cookie.getName()).isEqualTo(RefreshTokenCookie.NAME);
        assertThat(cookie.getValue()).isEmpty();
        assertThat(cookie.toString()).contains("Path=/api/v1/auth", "Secure", "HttpOnly", "SameSite=Lax", "Max-Age=0")
                .doesNotContain("Domain=");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"not-a-jwt", "a.b.c; Domain=example.com", "a.b.c\r\nInjected: header"})
    void rejectsInvalidCookieCredentialWithoutEchoingIt(String token) {
        assertThatThrownBy(() -> RefreshTokenCookie.issue(token)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid refresh cookie credential");
    }
}

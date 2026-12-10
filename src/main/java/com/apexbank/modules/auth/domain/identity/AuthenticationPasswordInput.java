package com.apexbank.modules.auth.domain.identity;

import java.nio.charset.StandardCharsets;

/** Defensive authentication input boundary, not a password-creation policy. */
public final class AuthenticationPasswordInput {

    public static final int MAX_UTF16_LENGTH = 4096;

    private AuthenticationPasswordInput() {
    }

    public static boolean isSupported(String password) {
        return password != null
                && !password.isEmpty()
                && password.length() <= MAX_UTF16_LENGTH
                && StandardCharsets.UTF_8.newEncoder().canEncode(password);
    }
}

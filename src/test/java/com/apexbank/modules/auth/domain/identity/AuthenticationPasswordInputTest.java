package com.apexbank.modules.auth.domain.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class AuthenticationPasswordInputTest {

    @ParameterizedTest
    @NullAndEmptySource
    void rejectsMissingPassword(String password) {
        assertThat(AuthenticationPasswordInput.isSupported(password)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"x", "  ", "  unchanged 😀  "})
    void acceptsValidInputWithoutApplyingCreationPolicy(String password) {
        assertThat(AuthenticationPasswordInput.isSupported(password)).isTrue();
    }

    @Test
    void measuresDefensiveLimitInUtf16UnitsAndRejectsMalformedUnicode() {
        assertThat(AuthenticationPasswordInput.isSupported("😀".repeat(2048))).isTrue();
        assertThat(AuthenticationPasswordInput.isSupported("😀".repeat(2048) + "x")).isFalse();
        assertThat(AuthenticationPasswordInput.isSupported("x" + (char) 0xD800)).isFalse();
        assertThat(AuthenticationPasswordInput.isSupported("x" + (char) 0xDC00)).isFalse();
    }
}

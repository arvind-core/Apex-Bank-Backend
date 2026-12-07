package com.apexbank.modules.auth.domain.identity;

import com.apexbank.modules.auth.application.identity.CustomerPasswordValidator;
import com.apexbank.shared.exception.ApexBankException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CustomerPasswordPolicyTest {

    @Test
    void usesApprovedPasswordLengthLimits() {

        assertThat(CustomerPasswordPolicy.MIN_LENGTH)
                .isEqualTo(12);

        assertThat(CustomerPasswordPolicy.MAX_LENGTH)
                .isEqualTo(128);
    }

    @ParameterizedTest
    @ValueSource(ints = {12, 13, 64, 127, 128})
    void acceptsPermittedLengths(int length) {

        assertThat(
                CustomerPasswordPolicy.accepts(
                        "a".repeat(length)
                )
        ).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 11, 129, 256, 10000})
    void rejectsLengthsOutsidePolicy(int length) {

        assertThat(
                CustomerPasswordPolicy.accepts(
                        "a".repeat(length)
                )
        ).isFalse();
    }

    @Test
    void rejectsNullPassword() {

        assertThat(CustomerPasswordPolicy.accepts(null))
                .isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "abcdefghijkl",
            "ABCDEFGHIJKL",
            "123456789012",
            "!!!!!!!!!!!!",
            "            ",
            "  my password  ",
            "a memorable password phrase",
            "मेरा सुरक्षित पासवर्ड"
    })
    void doesNotImposeCharacterCompositionRules(
            String password
    ) {

        assertThat(CustomerPasswordPolicy.accepts(password))
                .isTrue();
    }

    @Test
    void countsSupplementaryUnicodeAsSingleCodePoints() {

        String emoji =
                new String(Character.toChars(0x1F600));

        String password = emoji.repeat(12);

        assertThat(password.length()).isEqualTo(24);

        assertThat(password.codePointCount(
                0, password.length()
        )).isEqualTo(12);

        assertThat(CustomerPasswordPolicy.accepts(password))
                .isTrue();

        assertThat(
                CustomerPasswordPolicy.accepts(
                        emoji.repeat(11)
                )
        ).isFalse();

        assertThat(
                CustomerPasswordPolicy.accepts(
                        emoji.repeat(128)
                )
        ).isTrue();

        assertThat(
                CustomerPasswordPolicy.accepts(
                        emoji.repeat(129)
                )
        ).isFalse();
    }

    @Test
    void rejectsMalformedUnicode() {

        String highSurrogate =
                String.valueOf(Character.MIN_HIGH_SURROGATE);

        String lowSurrogate =
                String.valueOf(Character.MIN_LOW_SURROGATE);

        assertThat(CustomerPasswordPolicy.accepts(
                "a".repeat(12) + highSurrogate
        )).isFalse();

        assertThat(CustomerPasswordPolicy.accepts(
                lowSurrogate + "a".repeat(12)
        )).isFalse();
    }

    @Test
    void applicationValidatorMapsPolicyViolationWithoutLeakingPassword() {

        String rejectedPassword = "secret123";

        assertThatThrownBy(() ->
                CustomerPasswordValidator.requireValid(
                        rejectedPassword
                )
        ).isInstanceOfSatisfying(
                ApexBankException.class,
                exception -> {

                    assertThat(exception.getErrorCode())
                            .isEqualTo("PASSWORD_POLICY_VIOLATION");

                    assertThat(exception.getStatus())
                            .isEqualTo(HttpStatus.BAD_REQUEST);

                    assertThat(exception.getMessage())
                            .contains("12", "128")
                            .doesNotContain(rejectedPassword);
                }
        );
    }
}
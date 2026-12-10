package com.apexbank.modules.auth.application.login;

import com.apexbank.shared.exception.ApexBankException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoginCredentialsTest {

    @Test
    void normalizesLoginIdWithoutChangingCase() {

        var credentials = new LoginCredentials(

                "  Customer123  ",

                "password"
        );

        assertThat(credentials.loginId())
                .isEqualTo("Customer123");
    }

    @ParameterizedTest
    @ValueSource(strings = {

            "a",

            "  password  ",

            "            ",

            "e\u0301-ग्राहक-😀",

            "password\0value"
    })
    void preservesPasswordExactly(String password) {

        var credentials = new LoginCredentials(

                "customer123",

                password
        );

        assertThat(credentials.password())
                .isSameAs(password);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {

            " ",

            "invalid\nidentifier",

            "\uD800",

            "\uDC00"
    })
    void rejectsInvalidLoginId(String loginId) {

        assertValidationFailure(() ->
                new LoginCredentials(

                        loginId,

                        "password"
                )
        );
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {

            "\uD800",

            "\uDC00"
    })
    void rejectsInvalidPasswordInput(String password) {

        assertValidationFailure(() ->
                new LoginCredentials(

                        "customer123",

                        password
                )
        );
    }

    @Test
    void rejectsExcessivelyLargeRawLoginIdBeforeNormalization() {

        String loginId =
                " ".repeat(4096) + "customer";

        assertValidationFailure(() ->
                new LoginCredentials(

                        loginId,

                        "password"
                )
        );
    }

    @Test
    void enforcesExistingNormalizedLoginIdBoundary() {

        String accepted = "a".repeat(64);

        assertThat(
                new LoginCredentials(
                        accepted,
                        "password"
                ).loginId()
        ).isEqualTo(accepted);

        assertValidationFailure(() ->
                new LoginCredentials(

                        "a".repeat(65),

                        "password"
                )
        );
    }

    @Test
    void enforcesDefensivePasswordLengthWithoutTruncation() {

        String accepted = "p".repeat(4096);

        assertThat(
                new LoginCredentials(
                        "customer123",
                        accepted
                ).password()
        ).isSameAs(accepted);

        assertValidationFailure(() ->
                new LoginCredentials(

                        "customer123",

                        "p".repeat(4097)
                )
        );
    }

    @Test
    void stringRepresentationDoesNotExposeCredentials() {

        var credentials = new LoginCredentials(

                "private-customer",

                "private-password"
        );

        assertThat(credentials.toString())

                .isEqualTo("LoginCredentials[REDACTED]")

                .doesNotContain(

                        credentials.loginId(),

                        credentials.password()
                );
    }

    private static void assertValidationFailure(
            Runnable operation
    ) {

        assertThatThrownBy(operation::run)

                .isInstanceOfSatisfying(

                        ApexBankException.class,

                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(
                                            "VALIDATION_FAILED"
                                    );

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.BAD_REQUEST
                                    );

                            assertThat(exception.getMessage())
                                    .isEqualTo(
                                            "One or more authentication "
                                                    + "fields are invalid."
                                    );

                            assertThat(exception.getCause())
                                    .isNull();

                            assertThat(exception.getDetails())
                                    .isNull();
                        }
                );
    }
}

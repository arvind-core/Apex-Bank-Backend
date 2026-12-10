package com.apexbank.modules.auth.application.registration;

import com.apexbank.shared.exception.ApexBankException;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionSystemException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegistrationPersistenceFailureMapperTest {

    @ParameterizedTest
    @CsvSource({
            "uk_user_account_login_id, LOGIN_ID_ALREADY_IN_USE",
            "uk_customer_email_lower, EMAIL_ALREADY_IN_USE",
            "uk_customer_phone_number, MOBILE_NUMBER_ALREADY_IN_USE"
    })
    void mapsRecognizedUniqueViolations(
            String constraint,
            String expectedCode
    ) {

        ConstraintViolationException violation =
                violation("23505", constraint);

        RuntimeException translated =
                RegistrationPersistenceFailureMapper.translate(
                        new DataIntegrityViolationException(
                                "Sensitive database details",
                                violation
                        )
                );

        assertThat(translated)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(expectedCode);

                            assertThat(exception.getStatus())
                                    .isEqualTo(HttpStatus.CONFLICT);

                            assertThat(exception.getDetails())
                                    .isNull();

                            assertThat(exception.getCause())
                                    .isNull();

                            assertThat(exception.getMessage())
                                    .doesNotContain(
                                            "Sensitive database details",
                                            constraint
                                    );
                        }
                );
    }

    @Test
    void recognizesConstraintThroughTransactionWrappers() {

        RuntimeException wrapped =
                new TransactionSystemException(
                        "Transaction completion failed",
                        new DataIntegrityViolationException(
                                "Persistence failure",
                                violation(
                                        "23505",
                                        "uk_customer_email_lower"
                                )
                        )
                );

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        wrapped
                )
        ).isInstanceOfSatisfying(
                ApexBankException.class,
                exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo("EMAIL_ALREADY_IN_USE")
        );
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "uk_idempotency_record_scope",
            "uk_upi_default_phone_customer",
            "pk_user_account",
            "unknown_constraint"
    })
    void preservesUnknownUniqueViolations(String constraint) {

        RuntimeException failure =
                new DataIntegrityViolationException(
                        "Unexpected integrity failure",
                        violation("23505", constraint)
                );

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        failure
                )
        ).isSameAs(failure);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "23503",
            "23514",
            "23502",
            "40001",
            "40P01"
    })
    void doesNotMapOtherSqlStates(String sqlState) {

        RuntimeException failure =
                new DataIntegrityViolationException(
                        "Unexpected persistence failure",
                        violation(
                                sqlState,
                                "uk_customer_email_lower"
                        )
                );

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        failure
                )
        ).isSameAs(failure);
    }

    @Test
    void preservesExistingApplicationException() {

        ApexBankException failure = new ApexBankException(
                "INVALID_CHALLENGE",
                HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid."
        );

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        failure
                )
        ).isSameAs(failure);
    }

    @Test
    void doesNotClassifyBasedOnExceptionMessage() {

        RuntimeException failure = new IllegalStateException(
                "23505 uk_customer_email_lower"
        );

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        failure
                )
        ).isSameAs(failure);
    }

    @Test
    void preservesUnexpectedRuntimeFailures() {

        RuntimeException failure =
                new IllegalStateException("Unexpected failure");

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        failure
                )
        ).isSameAs(failure);
    }

    @Test
    void cyclicCauseChainDoesNotCauseInfiniteTraversal() {

        RuntimeException first = new RuntimeException("first");

        RuntimeException second = new RuntimeException("second");

        first.initCause(second);

        second.initCause(first);

        assertThat(
                RegistrationPersistenceFailureMapper.translate(
                        first
                )
        ).isSameAs(first);
    }

    private static ConstraintViolationException violation(
            String sqlState,
            String constraint
    ) {

        ConstraintViolationException exception =
                mock(ConstraintViolationException.class);

        when(exception.getSQLState())
                .thenReturn(sqlState);

        when(exception.getConstraintName())
                .thenReturn(constraint);

        return exception;
    }
}
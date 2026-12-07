package com.apexbank.modules.auth.application.registration;

import com.apexbank.shared.exception.ApexBankException;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.http.HttpStatus;

final class RegistrationPersistenceFailureMapper {

    private static final String UNIQUE_VIOLATION_SQL_STATE =
            "23505";

    private static final String LOGIN_ID_CONSTRAINT =
            "uk_user_account_login_id";

    private static final String EMAIL_CONSTRAINT =
            "uk_customer_email_lower";

    private static final String PHONE_NUMBER_CONSTRAINT =
            "uk_customer_phone_number";

    private RegistrationPersistenceFailureMapper() {
    }

    static RuntimeException translate(
            RuntimeException failure
    ) {

        // Preserve existing application-level error contracts.
        if (failure instanceof ApexBankException) {

            return failure;
        }

        Set<Throwable> visited =
                Collections.newSetFromMap(
                        new IdentityHashMap<>()
                );

        Throwable current = failure;

        // Persistence exceptions may be wrapped by Hibernate,
        // Spring Data or the transaction manager.
        while (current != null && visited.add(current)) {

            if (current instanceof ConstraintViolationException
                    violation
                    && UNIQUE_VIOLATION_SQL_STATE.equals(
                    violation.getSQLState()
            )) {

                RuntimeException mapped = mapConstraint(
                        violation.getConstraintName()
                );

                if (mapped != null) {

                    return mapped;
                }
            }

            current = current.getCause();
        }

        // Unknown integrity failures and infrastructure
        // errors must retain their original semantics.
        return failure;
    }

    private static ApexBankException mapConstraint(
            String constraintName
    ) {

        if (constraintName == null) {

            return null;
        }

        return switch (constraintName) {

            case LOGIN_ID_CONSTRAINT ->
                    new ApexBankException(
                            "LOGIN_ID_ALREADY_IN_USE",
                            HttpStatus.CONFLICT,
                            "The requested login ID is already in use."
                    );

            case EMAIL_CONSTRAINT ->
                    new ApexBankException(
                            "EMAIL_ALREADY_IN_USE",
                            HttpStatus.CONFLICT,
                            "The requested email is already in use."
                    );

            case PHONE_NUMBER_CONSTRAINT ->
                    new ApexBankException(
                            "MOBILE_NUMBER_ALREADY_IN_USE",
                            HttpStatus.CONFLICT,
                            "The requested mobile number is already in use."
                    );

            default -> null;
        };
    }
}
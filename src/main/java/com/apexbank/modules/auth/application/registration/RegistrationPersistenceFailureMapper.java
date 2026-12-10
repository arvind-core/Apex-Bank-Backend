package com.apexbank.modules.auth.application.registration;

import com.apexbank.modules.auth.application.identity.IdentityUniqueConstraint;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

final class RegistrationPersistenceFailureMapper {

    private static final String LOGIN_ID_CONSTRAINT =
            "uk_user_account_login_id";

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

        return IdentityUniqueConstraint.violatedBy(failure)
                .map(RegistrationPersistenceFailureMapper::mapConstraint)
                .orElse(failure);
    }

    private static RuntimeException mapConstraint(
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

            case IdentityUniqueConstraint.CUSTOMER_EMAIL ->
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
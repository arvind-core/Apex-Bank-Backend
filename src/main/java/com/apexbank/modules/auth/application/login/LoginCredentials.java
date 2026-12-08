package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.shared.exception.ApexBankException;

import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;

record LoginCredentials(
        String loginId,
        String password
) {

    private static final int MAX_RAW_LOGIN_ID_LENGTH =
            4096;

    private static final int MAX_PASSWORD_LENGTH =
            4096;

    LoginCredentials {

        if (loginId == null
                || loginId.length() > MAX_RAW_LOGIN_ID_LENGTH
                || password == null
                || password.isEmpty()
                || password.length() > MAX_PASSWORD_LENGTH) {

            throw invalidCredentialsInput();
        }

        var encoder =
                StandardCharsets.UTF_8.newEncoder();

        if (!encoder.canEncode(loginId)
                || !encoder.canEncode(password)) {

            throw invalidCredentialsInput();
        }

        try {

            loginId = UserAccount.normalizeLoginId(
                    loginId
            );

        } catch (IllegalArgumentException exception) {

            throw invalidCredentialsInput();
        }

        // Never trim, normalize or transform the password.
    }

    private static ApexBankException invalidCredentialsInput() {

        return new ApexBankException(

                "VALIDATION_FAILED",

                HttpStatus.BAD_REQUEST,

                "One or more authentication fields are invalid."
        );
    }

    @Override
    public String toString() {

        return "LoginCredentials[REDACTED]";
    }
}

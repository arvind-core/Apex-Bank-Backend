package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.CustomerPasswordPolicy;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

public final class CustomerPasswordValidator {

    private CustomerPasswordValidator() {
    }

    public static void requireValid(String password) {

        if (!CustomerPasswordPolicy.accepts(password)) {

            throw new ApexBankException(
                    "PASSWORD_POLICY_VIOLATION",
                    HttpStatus.BAD_REQUEST,
                    "Password must contain between "
                            + CustomerPasswordPolicy.MIN_LENGTH
                            + " and "
                            + CustomerPasswordPolicy.MAX_LENGTH
                            + " valid Unicode code points."
            );
        }
    }
}
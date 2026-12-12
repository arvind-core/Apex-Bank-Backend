package com.apexbank.modules.auth.application.identity;

import com.apexbank.modules.auth.domain.identity.EmployeePasswordPolicy;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

public final class EmployeePasswordValidator {
    private EmployeePasswordValidator() { }

    public static void requireValid(String password) {
        if (!EmployeePasswordPolicy.accepts(password)) {
            throw new ApexBankException("PASSWORD_POLICY_VIOLATION", HttpStatus.BAD_REQUEST,
                    "Choose a nonblank password of 16 to 128 Unicode code points.");
        }
    }
}

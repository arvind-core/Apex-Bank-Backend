package com.apexbank.modules.organization.application.management;

import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

final class ManagerChangeReason {
    private ManagerChangeReason() {}

    static String normalize(String reason) {
        String value = reason == null ? "" : reason.strip();
        if (value.isBlank() || value.length() > 500 || value.codePoints().allMatch(Character::isSpaceChar)
                || value.codePoints().anyMatch(point -> Character.isISOControl(point)
                || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "A valid reason is required.");
        }
        return value;
    }
}

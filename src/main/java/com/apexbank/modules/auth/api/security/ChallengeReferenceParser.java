package com.apexbank.modules.auth.api.security;

import com.apexbank.shared.exception.ApexBankException;

import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;

public final class ChallengeReferenceParser {

    private static final Pattern UUID_FORMAT =
            Pattern.compile(
                    "[0-9a-fA-F]{8}-"
                            + "[0-9a-fA-F]{4}-"
                            + "[0-9a-fA-F]{4}-"
                            + "[0-9a-fA-F]{4}-"
                            + "[0-9a-fA-F]{12}"
            );

    private ChallengeReferenceParser() {
    }

    public static UUID parse(String value) {

        if (value == null
                || !UUID_FORMAT.matcher(value).matches()) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid challenge identifier is required."
            );
        }

        return UUID.fromString(value);
    }
}

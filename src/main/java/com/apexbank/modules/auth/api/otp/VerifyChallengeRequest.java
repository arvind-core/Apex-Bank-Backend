package com.apexbank.modules.auth.api.otp;

import com.apexbank.shared.exception.ApexBankException;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

public record VerifyChallengeRequest(

        @NotNull(message = "OTP code is required.")
        JsonNode code

) {

    String validatedCode() {

        if (code == null || !code.isString()) {
            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "The OTP code must be a JSON string."
            );
        }

        return code.stringValue();
    }

    @Override
    public String toString() {
        return "VerifyChallengeRequest[REDACTED]";
    }
}
package com.apexbank.modules.auth.api.registration;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.shared.exception.ApexBankException;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

import org.springframework.http.HttpStatus;

import tools.jackson.databind.JsonNode;

record RegistrationCompletionRequest(

        @NotNull(
                message = "Verification challenge ID is required."
        )
        JsonNode verificationChallengeId

) {

    UUID validatedChallengeId() {

        if (verificationChallengeId == null
                || !verificationChallengeId.isString()) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid verification challenge ID is required."
            );
        }

        return ChallengeReferenceParser.parse(
                verificationChallengeId.stringValue()
        );
    }

    @Override
    public String toString() {
        return "RegistrationCompletionRequest[REDACTED]";
    }
}

package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpCodeLength;
import com.apexbank.shared.exception.ApexBankException;
import java.util.UUID;
import org.springframework.http.HttpStatus;

/** Common HTTP-independent input and rejection contract for OTP verification. */
final class OtpVerificationContract {
    private OtpVerificationContract() { }

    static void requireReference(UUID reference) {

        if (reference == null) {
            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid challenge identifier is required."
            );
        }
    }

    static void validateCode(String code) {

        if (code == null
                || !OtpCodeLength.isSupported(code.length())
                || !code.chars().allMatch(
                character ->
                        character >= '0'
                                && character <= '9'
        )) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid OTP code is required."
            );
        }
    }

    private static ApexBankException invalidChallenge() {

        return new ApexBankException(
                "INVALID_CHALLENGE",
                HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid."
        );
    }

    static ApexBankException rejected(
            OtpVerificationOutcome outcome
    ) {

        return switch (outcome) {

            case INVALID_CHALLENGE -> invalidChallenge();

            case CHALLENGE_EXPIRED ->
                    new ApexBankException(
                            "CHALLENGE_EXPIRED",
                            HttpStatus.CONFLICT,
                            "The OTP challenge has expired."
                    );

            case INVALID_OTP ->
                    new ApexBankException(
                            "INVALID_OTP",
                            HttpStatus.BAD_REQUEST,
                            "The verification code is invalid."
                    );

            case OTP_ATTEMPTS_EXCEEDED ->
                    new ApexBankException(
                            "OTP_ATTEMPTS_EXCEEDED",
                            HttpStatus.CONFLICT,
                            "The permitted OTP attempts have been exceeded."
                    );

            case VERIFIED ->
                    throw new IllegalStateException(
                            "Unexpected successful verification outcome"
                    );
        };
    }

}

package com.apexbank.modules.auth.application.recovery;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.auth.application.otp.RecoveryOtpIssuer;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
public class CustomerRecoveryService {
    private final RecoveryOtpIssuer otp;
    private final Validator validator;

    CustomerRecoveryService(RecoveryOtpIssuer otp, Validator validator) {
        this.otp = otp;
        this.validator = validator;
    }

    public ChallengeResponse forgotUserId(String email, String trustedIp) {
        requireSafeInput(email);
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || normalized.length() > 254
                || normalized.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c))
                || !validator.validate(new EmailAddress(normalized)).isEmpty()) {
            throw invalidInput();
        }
        return initiate(OtpPurpose.FORGOT_USER_ID, normalized, trustedIp);
    }

    public ChallengeResponse forgotPassword(String loginId, String trustedIp) {
        requireSafeInput(loginId);
        String normalized;
        try {
            normalized = UserAccount.normalizeLoginId(loginId);
        } catch (IllegalArgumentException invalid) {
            throw invalidInput();
        }
        return initiate(OtpPurpose.FORGOT_PASSWORD, normalized, trustedIp);
    }

    public ChallengeResponse resend(UUID challengeId, String trustedIp) {
        var challenge = otp.resendCustomer(challengeId, trustedIp);
        return new ChallengeResponse("RESENT", challenge.challengeId(), challenge.expiresAt(), challenge.timing());
    }

    public void resetPassword(UUID challengeId, String newPassword, String trustedIp) {
        otp.resetCustomerPassword(challengeId, newPassword, trustedIp);
    }

    private ChallengeResponse initiate(OtpPurpose purpose, String identifier, String trustedIp) {
        var challenge = otp.initiateCustomer(purpose, identifier, trustedIp);
        return new ChallengeResponse("VERIFICATION_REQUIRED", challenge.challengeId(), challenge.expiresAt(), challenge.timing());
    }

    private static void requireSafeInput(String input) {
        if (input == null || input.length() > 4096 || input.chars().anyMatch(Character::isISOControl)
                || !StandardCharsets.UTF_8.newEncoder().canEncode(input)) {
            throw invalidInput();
        }
    }

    private static ApexBankException invalidInput() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid recovery request.");
    }

    public record ChallengeResponse(String status, UUID challengeId, Instant expiresAt,
                                    @JsonUnwrapped OtpChallengeTiming timing) {
        @Override public String toString() { return "RecoveryChallengeResponse[REDACTED]"; }
    }

    private record EmailAddress(@Email String value) {
        @Override public String toString() { return "RecoveryEmail[REDACTED]"; }
    }
}

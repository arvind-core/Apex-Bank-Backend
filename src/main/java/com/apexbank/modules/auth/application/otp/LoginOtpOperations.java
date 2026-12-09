package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.identity.VerifiedLoginState;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Internal login-only OTP boundary. No raw code, destination or owner supplied by HTTP clients. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "apexbank.auth.otp", name = "enabled", havingValue = "true")
public class LoginOtpOperations {
    private final OtpChallengeIssuer issuer;

    LoginOtpOperations(OtpChallengeIssuer issuer) { this.issuer = issuer; }

    public Challenge issue(VerifiedLoginState state, String trustedClientIp) {
        OtpRequestContext context = requestContext(trustedClientIp);
        try {
            var issued = issuer.issueLogin(state, context);
            return new Challenge(issued.challengeReference(), issued.expiresAt());
        } catch (OtpChallengeIssuer.LoginChallengeRejected rejected) {
            throw rejection(rejected);
        }
    }

    public Challenge resend(UUID reference, String trustedClientIp) {
        OtpRequestContext context = requestContext(trustedClientIp);
        try {
            var issued = issuer.resendLogin(reference, context);
            return new Challenge(issued.challengeReference(), issued.expiresAt());
        } catch (OtpChallengeIssuer.LoginChallengeRejected rejected) {
            throw rejection(rejected);
        }
    }

    private static ApexBankException rejection(OtpChallengeIssuer.LoginChallengeRejected rejected) {
        if ("OTP_ATTEMPTS_EXCEEDED".equals(rejected.errorCode())) {
            return new ApexBankException("OTP_ATTEMPTS_EXCEEDED", HttpStatus.CONFLICT,
                    "The permitted OTP attempts have been exceeded.");
        }
        return new ApexBankException("INVALID_CHALLENGE", HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid.");
    }

    private static OtpRequestContext requestContext(String ip) {
        try {
            return new OtpRequestContext(ip);
        } catch (IllegalArgumentException invalid) {
            throw new ApexBankException("OTP_CLIENT_IP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "OTP functionality is temporarily unavailable.");
        }
    }

    public record Challenge(UUID challengeId, Instant expiresAt) {
        @Override public String toString() { return "LoginOtpChallenge[REDACTED]"; }
    }
}

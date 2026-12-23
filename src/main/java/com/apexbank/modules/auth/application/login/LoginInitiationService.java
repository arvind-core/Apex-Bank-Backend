package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.apexbank.modules.auth.application.otp.LoginOtpOperations;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.http.HttpStatus;
import java.time.Instant;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

/** First-stage login application operation; never establishes authentication. */
@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.login.enabled", "apexbank.auth.otp.enabled"}, havingValue = "true")
final class LoginInitiationService {
    private final LoginService credentials;
    private final LoginOtpOperations otp;

    LoginInitiationService(LoginService credentials, LoginOtpOperations otp) {
        this.credentials = credentials;
        this.otp = otp;
    }

    Result initiateCustomer(String loginId, String password, String trustedClientIp) {
        return issue(credentials.verifyCredentials(loginId, password, trustedClientIp), trustedClientIp);
    }

    Result initiateEmployee(String loginId, String password, String trustedClientIp) {
        return issue(credentials.verifyEmployeeCredentials(loginId, password, trustedClientIp), trustedClientIp);
    }

    private Result issue(LoginCredentialVerifier.VerifiedIdentity verified, String trustedClientIp) {
        LoginOtpOperations.Challenge challenge;
        try {
            challenge = otp.issue(verified.loginState(), trustedClientIp);
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable("LOGIN_INITIATION");
        }
        log.atInfo().addKeyValue("event", "LOGIN_SECOND_FACTOR_REQUIRED")
                .addKeyValue("operation", "LOGIN_INITIATION").addKeyValue("outcome", "SUCCEEDED")
                .log("Login challenge committed; authentication incomplete");
        return new Result("SECOND_FACTOR_REQUIRED", challenge.challengeId(), challenge.expiresAt(), challenge.timing());
    }

    Result resend(UUID challengeId, String trustedClientIp, boolean employee) {
        try {
            var challenge = otp.resend(challengeId, trustedClientIp, employee);
            return new Result("SECOND_FACTOR_REQUIRED", challenge.challengeId(), challenge.expiresAt(), challenge.timing());
        } catch (DataAccessException | TransactionException failure) {
            throw unavailable("LOGIN_RESEND");
        }
    }

    private static ApexBankException unavailable(String operation) {
        log.atError().addKeyValue("event", "LOGIN_CHALLENGE_UNAVAILABLE")
                .addKeyValue("operation", operation).addKeyValue("outcome", "FAILED")
                .addKeyValue("errorCode", "AUTHENTICATION_UNAVAILABLE")
                .log("Login challenge temporarily unavailable");
        return new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication is temporarily unavailable.");
    }

    record Result(String status, UUID challengeId, Instant expiresAt, OtpChallengeTiming timing) {
        @Override public String toString() { return "LoginInitiationResult[REDACTED]"; }
    }
}

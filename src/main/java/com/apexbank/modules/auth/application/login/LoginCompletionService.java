package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.LoginOtpOperations;
import com.apexbank.modules.auth.application.token.TokenOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.ManagerReactivationStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthHttpActivation;
import org.springframework.core.env.Environment;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/** Second-stage application operation; no HTTP endpoint or SecurityContext mutation. */
@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.login.enabled", "apexbank.auth.otp.enabled",
        "apexbank.auth.jwt.enabled"}, havingValue = "true")
final class LoginCompletionService {
    private final LoginOtpOperations otp;
    private final UserAccountRepository accounts;
    private final TokenOperations tokens;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final ManagerReactivationStore reactivation;
    private final boolean cardRevealEnabled;

    LoginCompletionService(LoginOtpOperations otp, UserAccountRepository accounts,
                           TokenOperations tokens, AuditRecorder auditRecorder, Clock clock,
                           ManagerReactivationStore reactivation, Environment environment) {
        this.otp = otp;
        this.accounts = accounts;
        this.tokens = tokens;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
        this.reactivation = reactivation;
        this.cardRevealEnabled = AuthHttpActivation.cardNumberReveal(environment) || AuthHttpActivation.cardCvvReveal(environment);
    }

    Result completeCustomer(UUID challengeId, String code, String trustedClientIp) {
        return complete(challengeId, code, trustedClientIp, false);
    }

    Result completeEmployee(UUID challengeId, String code, String trustedClientIp) {
        return complete(challengeId, code, trustedClientIp, true);
    }

    private Result complete(UUID challengeId, String code, String trustedClientIp, boolean employee) {
        Result result;
        try {
            result = otp.complete(challengeId, code, trustedClientIp, employee, this::issue);
        } catch (ApexBankException rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            // Do not attach the original exception: provider/SQL diagnostics may be sensitive.
            throw unavailable();
        }
        log.atInfo().addKeyValue("event", "LOGIN_SUCCEEDED")
                .addKeyValue("operation", "LOGIN_COMPLETION").addKeyValue("outcome", "SUCCEEDED")
                .log("Second-factor authentication committed");
        return result;
    }

    private Result issue(LoginOtpOperations.CompletionIdentity identity) {
        // The OTP transaction already holds the account lock. No network calls here.
        try {
            var account = accounts.findByIdForUpdate(identity.userId()).orElseThrow();
            if (account.getRole() != identity.role()) {
                throw new IllegalStateException("Authentication identity changed");
            }
            account.recordLogin(clock.instant().truncatedTo(ChronoUnit.MICROS));
            accounts.saveAndFlush(account);
            auditRecorder.recordActorEvent(identity.userId(), identity.role().name(), null,
                    "LOGIN_SUCCEEDED", "USER_ACCOUNT", identity.userId().toString());
            UUID generation = reactivation.accessGeneration(account);
            boolean bindSession = cardRevealEnabled && identity.role() == UserRole.CUSTOMER;
            var access = bindSession ? null : Objects.requireNonNull(generation == null
                    ? tokens.issueAccessToken(identity.userId(), identity.role())
                    : tokens.issueManagerAccessToken(identity.userId(), generation));
            var refresh = Objects.requireNonNull(tokens.issueRefreshToken(
                    identity.userId(), account.getAuthRevision()));
            if (bindSession) {
                access = Objects.requireNonNull(tokens.issueCustomerSessionAccessToken(identity.userId(), refresh.tokenValue()));
            }
            return new Result("AUTHENTICATED", requireToken(access.tokenValue()), "Bearer",
                    Objects.requireNonNull(access.expiresAt()),
                    new User(identity.userId(), identity.role()), requireToken(refresh.tokenValue()));
        } catch (RuntimeException failure) {
            // A signing, account-write or audit failure aborts the enclosing transaction.
            throw unavailable();
        }
    }

    private static String requireToken(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("Token issuance returned no credential");
        }
        return token;
    }

    private static ApexBankException unavailable() {
        log.atError().addKeyValue("event", "LOGIN_COMPLETION_UNAVAILABLE")
                .addKeyValue("operation", "LOGIN_COMPLETION").addKeyValue("outcome", "FAILED")
                .addKeyValue("errorCode", "AUTHENTICATION_UNAVAILABLE")
                .log("Authentication is temporarily unavailable");
        return new ApexBankException("AUTHENTICATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Authentication is temporarily unavailable.");
    }

    record Result(String status, String accessToken, String tokenType, Instant expiresAt,
                  User user, @JsonIgnore String refreshToken) {
        @Override public String toString() { return "LoginCompletionResult[REDACTED]"; }
    }

    record User(UUID userId, UserRole role) {
        @Override public String toString() { return "LoginCompletionUser[REDACTED]"; }
    }
}

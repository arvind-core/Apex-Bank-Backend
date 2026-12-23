package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

/** Application boundary for the customer and employee HTTP login workflows. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.login.enabled", "apexbank.auth.otp.enabled",
        "apexbank.auth.jwt.enabled"}, havingValue = "true")
public class LoginHttpOperations {
    private final LoginInitiationService initiation;
    private final LoginCompletionService completion;

    LoginHttpOperations(LoginInitiationService initiation, LoginCompletionService completion) {
        this.initiation = initiation;
        this.completion = completion;
    }

    public Challenge initiate(String loginId, String password, String clientIp) {
        return challenge(initiation.initiateCustomer(loginId, password, clientIp));
    }

    public Session complete(UUID challengeId, String code, String clientIp) {
        return session(completion.completeCustomer(challengeId, code, clientIp));
    }

    public Challenge initiateEmployee(String loginId, String password, String clientIp) {
        return challenge(initiation.initiateEmployee(loginId, password, clientIp));
    }

    public Session completeEmployee(UUID challengeId, String code, String clientIp) {
        return session(completion.completeEmployee(challengeId, code, clientIp));
    }

    public Challenge resendEmployee(UUID challengeId, String clientIp) {
        return challenge(initiation.resend(challengeId, clientIp, true));
    }

    private static Challenge challenge(LoginInitiationService.Result result) {
        return new Challenge(result.status(), result.challengeId(), result.expiresAt(), result.timing());
    }

    private static Session session(LoginCompletionService.Result result) {
        return new Session(result.accessToken(), result.expiresAt(),
                result.user().userId(), result.user().role(), result.refreshToken());
    }

    public record Challenge(String status, UUID challengeId, Instant expiresAt,
                            @JsonUnwrapped OtpChallengeTiming timing) {
        @Override public String toString() { return "LoginChallenge[REDACTED]"; }
    }

    public record Session(String accessToken, Instant expiresAt, UUID userId, UserRole role,
                          @JsonIgnore String refreshToken) {
        @Override public String toString() { return "LoginSession[REDACTED]"; }
    }
}

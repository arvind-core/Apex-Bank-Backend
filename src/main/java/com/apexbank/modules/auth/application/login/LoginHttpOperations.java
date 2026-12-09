package com.apexbank.modules.auth.application.login;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

/** Application boundary for public customer login. */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.login.enabled", "apexbank.auth.otp.enabled",
        "apexbank.auth.jwt.enabled", "apexbank.auth.login.http-enabled"}, havingValue = "true")
public class LoginHttpOperations {
    private final LoginInitiationService initiation;
    private final LoginCompletionService completion;

    LoginHttpOperations(LoginInitiationService initiation, LoginCompletionService completion) {
        this.initiation = initiation;
        this.completion = completion;
    }

    public Challenge initiate(String loginId, String password, String clientIp) {
        var result = initiation.initiateCustomer(loginId, password, clientIp);
        return new Challenge(result.status(), result.challengeId(), result.expiresAt());
    }

    public Session complete(UUID challengeId, String code, String clientIp) {
        var result = completion.completeCustomer(challengeId, code, clientIp);
        return new Session(result.accessToken(), result.expiresAt(),
                result.user().userId(), result.user().role(), result.refreshToken());
    }

    public record Challenge(String status, UUID challengeId, Instant expiresAt) {
        @Override public String toString() { return "LoginChallenge[REDACTED]"; }
    }

    public record Session(String accessToken, Instant expiresAt, UUID userId, UserRole role,
                          @JsonIgnore String refreshToken) {
        @Override public String toString() { return "LoginSession[REDACTED]"; }
    }
}

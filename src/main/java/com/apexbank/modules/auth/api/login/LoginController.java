package com.apexbank.modules.auth.api.login;

import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.api.security.RefreshTokenCookie;
import com.apexbank.modules.auth.application.login.LoginHttpOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.exception.ApexBankException;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(path = "/api/v1/auth", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.login.enabled", "apexbank.auth.otp.enabled",
        "apexbank.auth.jwt.enabled", "apexbank.auth.login.http-enabled"}, havingValue = "true")
class LoginController {
    private final LoginHttpOperations login;
    private final OtpClientIpResolver clientIp;

    LoginController(LoginHttpOperations login, OtpClientIpResolver clientIp) {
        this.login = login;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginHttpOperations.Challenge> initiate(@RequestBody Credentials body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var result = login.initiate(requiredString(body.loginId()), requiredString(body.password()),
                clientIp.resolve(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/verify-second-factor", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AuthenticationResponse> complete(@RequestBody SecondFactor body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return authenticated(login.complete(reference(requiredString(body.challengeId())), requiredString(body.code()),
                clientIp.resolve(request)));
    }

    static UUID reference(String reference) {
        UUID id = ChallengeReferenceParser.parse(reference);
        if (!id.toString().equals(reference)) {
            throw invalidBody();
        }
        return id;
    }

    static ResponseEntity<AuthenticationResponse> authenticated(LoginHttpOperations.Session session) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, RefreshTokenCookie.issue(session.refreshToken()).toString())
                .body(new AuthenticationResponse("AUTHENTICATED", session.accessToken(), "Bearer",
                        session.expiresAt(), new User(session.userId(), session.role())));
    }

    static String requiredString(JsonNode value) {
        if (value == null || !value.isString()) {
            throw invalidBody();
        }
        return value.stringValue();
    }

    record Credentials(JsonNode loginId, JsonNode password) {
        @JsonAnySetter
        void rejectUnknown(String name, JsonNode value) {
            throw invalidBody();
        }

        @Override public String toString() { return "Credentials[REDACTED]"; }
    }

    record SecondFactor(JsonNode challengeId, JsonNode code) {
        @JsonAnySetter
        void rejectUnknown(String name, JsonNode value) {
            throw invalidBody();
        }

        @Override public String toString() { return "SecondFactor[REDACTED]"; }
    }

    private static ApexBankException invalidBody() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                "Invalid authentication request.");
    }

    record AuthenticationResponse(String status, String accessToken, String tokenType, Instant expiresAt, User user) {
        @Override public String toString() { return "AuthenticationResponse[REDACTED]"; }
    }

    record User(UUID userId, UserRole role) {
        @Override public String toString() { return "AuthenticationUser[REDACTED]"; }
    }
}

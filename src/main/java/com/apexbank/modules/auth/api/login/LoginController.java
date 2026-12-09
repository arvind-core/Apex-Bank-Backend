package com.apexbank.modules.auth.api.login;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.api.security.RefreshTokenCookie;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.login.LoginHttpOperations;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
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
    private final CurrentIdentityService identities;
    private final OtpClientIpResolver clientIp;

    LoginController(LoginHttpOperations login, CurrentIdentityService identities, OtpClientIpResolver clientIp) {
        this.login = login;
        this.identities = identities;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoginHttpOperations.Challenge> initiate(@RequestBody Credentials body, HttpServletRequest request) {
        requireSameOrigin(request);
        var result = login.initiate(requiredString(body.loginId()), requiredString(body.password()),
                clientIp.resolve(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = "/verify-second-factor", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AuthenticationResponse> complete(@RequestBody SecondFactor body, HttpServletRequest request) {
        requireSameOrigin(request);
        String reference = requiredString(body.challengeId());
        UUID id = ChallengeReferenceParser.parse(reference);
        if (!id.toString().equals(reference)) {
            throw invalidBody();
        }
        var result = login.complete(id, requiredString(body.code()), clientIp.resolve(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, RefreshTokenCookie.issue(result.refreshToken()).toString())
                .body(new AuthenticationResponse("AUTHENTICATED", result.accessToken(), "Bearer",
                        result.expiresAt(), new User(result.userId(), result.role())));
    }

    @GetMapping("/me")
    ResponseEntity<CurrentIdentityService.Identity> me(@AuthenticationPrincipal AuthenticatedIdentity identity) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(identities.current(identity));
    }

    private static void requireSameOrigin(HttpServletRequest request) {
        var origins = Collections.list(request.getHeaders(HttpHeaders.ORIGIN));
        var fetchSites = Collections.list(request.getHeaders("Sec-Fetch-Site"));
        // Local direct connections only. Compare against the connector, never forwarded headers or Host.
        int port = request.getLocalPort();
        String scheme = request.isSecure() ? "https" : "http";
        String suffix = port == (request.isSecure() ? 443 : 80) ? "" : ":" + port;
        if ((!origins.isEmpty() && !origins.equals(List.of(scheme + "://localhost" + suffix))
                && !origins.equals(List.of(scheme + "://127.0.0.1" + suffix)))
                || (!fetchSites.isEmpty() && !fetchSites.equals(List.of("same-origin")))) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
    }

    private static String requiredString(JsonNode value) {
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

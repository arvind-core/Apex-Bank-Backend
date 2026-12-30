package com.apexbank.modules.auth.api.session;

import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import org.springframework.core.env.Environment;
import com.apexbank.modules.auth.api.security.RefreshTokenCookie;
import com.apexbank.modules.auth.api.security.AuthRequestBody;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
@Conditional(com.apexbank.shared.security.AuthHttpActivation.SupportedProfile.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.jwt.enabled", "apexbank.auth.session.enabled",
        "apexbank.auth.session.http-enabled"}, havingValue = "true")
class SessionController {
    private final SessionService sessions;

    private final Environment environment;

    SessionController(SessionService sessions, Environment environment) {
        this.environment = environment;
        this.sessions = sessions;
    }

    @PostMapping(path = "/refresh", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AccessResponse> refresh(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                           HttpServletRequest request) {
        String credential = readCredential(request);
        var rotated = sessions.rotateCustomer(credential, expectedUserId(actor), AuthHttpActivation.requireTrustedClientIp(environment, request));
        return rotationResponse(rotated);
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                HttpServletRequest request) {
        String credential = readCredential(request);
        sessions.revoke(credential, expectedUserId(actor), AuthHttpActivation.requireTrustedClientIp(environment, request));
        return logoutResponse();
    }

    static ResponseEntity<AccessResponse> rotationResponse(SessionService.Rotation rotated) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, RefreshTokenCookie.issue(rotated.refreshToken()).toString())
                .body(new AccessResponse(rotated.accessToken(), "Bearer", rotated.expiresAt()));
    }

    static ResponseEntity<Void> logoutResponse() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, RefreshTokenCookie.clear().toString())
                .build();
    }

    static String readCredential(HttpServletRequest request) {
        AuthBrowserOrigin.requireSessionRequest(request);
        AuthRequestBody.requireEmpty(request, "Session endpoints do not accept a request body.");
        return RefreshTokenCookie.read(request);
    }

    static UUID expectedUserId(AuthenticatedIdentity actor) {
        return actor == null ? null : actor.userId();
    }

    record AccessResponse(String accessToken, String tokenType, Instant expiresAt) {
        @Override public String toString() { return "AccessResponse[REDACTED]"; }
    }
}

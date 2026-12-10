package com.apexbank.modules.auth.api.session;

import com.apexbank.modules.auth.api.security.AuthBrowserOrigin;
import com.apexbank.modules.auth.api.security.RefreshTokenCookie;
import com.apexbank.modules.auth.application.session.SessionService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
@Profile({"local & !prod", "test & !prod"})
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.jwt.enabled", "apexbank.auth.session.enabled",
        "apexbank.auth.session.http-enabled"}, havingValue = "true")
class SessionController {
    private final SessionService sessions;

    SessionController(SessionService sessions) {
        this.sessions = sessions;
    }

    @PostMapping(path = "/refresh", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<AccessResponse> refresh(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                           HttpServletRequest request) {
        String credential = readCredential(request);
        var rotated = sessions.rotateCustomer(credential, expectedUserId(actor), request.getRemoteAddr());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, RefreshTokenCookie.issue(rotated.refreshToken()).toString())
                .body(new AccessResponse(rotated.accessToken(), "Bearer", rotated.expiresAt()));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                HttpServletRequest request) {
        String credential = readCredential(request);
        sessions.revoke(credential, expectedUserId(actor), request.getRemoteAddr());
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, RefreshTokenCookie.clear().toString())
                .build();
    }

    private static String readCredential(HttpServletRequest request) {
        AuthBrowserOrigin.requireSessionRequest(request);
        try {
            if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                        "Session endpoints do not accept a request body.");
            }
        } catch (IOException failure) {
            throw new ApexBankException("MALFORMED_REQUEST_BODY", HttpStatus.BAD_REQUEST,
                    "Request body could not be read.");
        }
        return RefreshTokenCookie.read(request);
    }

    private static UUID expectedUserId(AuthenticatedIdentity actor) {
        return actor == null ? null : actor.userId();
    }

    record AccessResponse(String accessToken, String tokenType, Instant expiresAt) {
        @Override public String toString() { return "AccessResponse[REDACTED]"; }
    }
}

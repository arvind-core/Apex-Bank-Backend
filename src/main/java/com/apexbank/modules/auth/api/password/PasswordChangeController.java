package com.apexbank.modules.auth.api.password;

import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.PasswordChangeOperations;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@Conditional(com.apexbank.shared.security.AuthHttpActivation.SupportedProfile.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.jwt.enabled",
        "apexbank.auth.password-change.http-enabled"}, havingValue = "true")
class PasswordChangeController {
    private final PasswordChangeOperations passwords;
    private final OtpClientIpResolver clientIp;

    PasswordChangeController(PasswordChangeOperations passwords, OtpClientIpResolver clientIp) {
        this.passwords = passwords;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/api/v1/auth/change-password", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PasswordChangeOperations.Challenge> change(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestBody ChangeRequest body, HttpServletRequest request) {
        if (actor == null || !"CUSTOMER".equals(actor.role())) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
        AuthBrowserOrigin.requireSameOrigin(request);
        UUID reference = body.verificationChallengeId() == null || body.verificationChallengeId().isNull()
                ? null : ChallengeReferenceParser.parse(requiredString(body.verificationChallengeId()));
        var challenge = passwords.change(actor.userId(), requiredString(body.currentPassword()),
                requiredString(body.newPassword()), reference, clientIp.resolve(request));
        return challenge.map(value -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(value))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    static String requiredString(JsonNode value) {
        if (value == null || !value.isString()) {
            throw invalidBody();
        }
        return value.stringValue();
    }

    private static ApexBankException invalidBody() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid password change request.");
    }

    record ChangeRequest(JsonNode currentPassword, JsonNode newPassword, JsonNode verificationChallengeId) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalidBody(); }
        @Override public String toString() { return "PasswordChangeRequest[REDACTED]"; }
    }
}

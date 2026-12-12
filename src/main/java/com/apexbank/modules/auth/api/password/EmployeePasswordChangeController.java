package com.apexbank.modules.auth.api.password;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.PasswordChangeOperations;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
@RequestMapping(path = "/api/v1/auth/employee/change-password", consumes = MediaType.APPLICATION_JSON_VALUE,
        produces = MediaType.APPLICATION_JSON_VALUE)
class EmployeePasswordChangeController {
    private final PasswordChangeOperations passwords;
    private final OtpClientIpResolver clientIp;

    EmployeePasswordChangeController(PasswordChangeOperations passwords, OtpClientIpResolver clientIp) {
        this.passwords = passwords;
        this.clientIp = clientIp;
    }

    @PostMapping
    ResponseEntity<PasswordChangeOperations.Challenge> change(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestBody PasswordChangeController.ChangeRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        UUID reference = body.verificationChallengeId() == null ? null
                : ChallengeReferenceParser.parse(PasswordChangeController.requiredString(body.verificationChallengeId()));
        return passwords.changeEmployee(actor, PasswordChangeController.requiredString(body.currentPassword()),
                        PasswordChangeController.requiredString(body.newPassword()), reference, clientIp.resolve(request))
                .map(challenge -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(challenge))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }

    @PostMapping("/{challengeId}/verify")
    ResponseEntity<PasswordChangeOperations.Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String challengeId, @RequestBody VerifyRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var result = passwords.verifyEmployee(actor, ChallengeReferenceParser.parse(challengeId),
                PasswordChangeController.requiredString(body.code()), clientIp.resolve(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    record VerifyRequest(JsonNode code) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid OTP verification request.");
        }
        @Override public String toString() { return "EmployeePasswordVerificationRequest[REDACTED]"; }
    }
}

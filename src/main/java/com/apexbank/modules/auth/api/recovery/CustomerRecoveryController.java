package com.apexbank.modules.auth.api.recovery;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.recovery.CustomerRecoveryService;
import com.apexbank.modules.auth.application.recovery.CustomerRecoveryService.ChallengeResponse;
import com.apexbank.shared.exception.ApexBankException;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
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
@Conditional(com.apexbank.shared.security.AuthHttpActivation.SupportedProfile.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"apexbank.auth.otp.enabled", "apexbank.auth.recovery.http-enabled"}, havingValue = "true")
class CustomerRecoveryController {
    private final CustomerRecoveryService recovery;
    private final OtpClientIpResolver clientIp;

    CustomerRecoveryController(CustomerRecoveryService recovery, OtpClientIpResolver clientIp) {
        this.recovery = recovery;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/forgot-user-id", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ChallengeResponse> forgotUserId(@RequestBody EmailRequest body, HttpServletRequest request) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(
                recovery.forgotUserId(requiredString(body.email()), clientIp.resolve(request)));
    }

    @PostMapping(path = "/forgot-password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<ChallengeResponse> forgotPassword(@RequestBody LoginIdRequest body, HttpServletRequest request) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(
                recovery.forgotPassword(requiredString(body.loginId()), clientIp.resolve(request)));
    }

    @PostMapping(path = "/reset-password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> resetPassword(@RequestBody ResetPasswordRequest body, HttpServletRequest request) {
        recovery.resetPassword(ChallengeReferenceParser.parse(requiredString(body.challengeId())),
                requiredString(body.newPassword()), clientIp.resolve(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    record ResetPasswordRequest(JsonNode challengeId, JsonNode newPassword) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalidBody(); }
        @Override public String toString() { return "ResetPasswordRequest[REDACTED]"; }
    }

    private static String requiredString(JsonNode node) {
        if (node == null || !node.isString()) {
            throw invalidBody();
        }
        return node.stringValue();
    }

    private static ApexBankException invalidBody() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid recovery request.");
    }

    record EmailRequest(JsonNode email) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalidBody(); }
        @Override public String toString() { return "RecoveryEmailRequest[REDACTED]"; }
    }

    record LoginIdRequest(JsonNode loginId) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalidBody(); }
        @Override public String toString() { return "RecoveryLoginIdRequest[REDACTED]"; }
    }
}

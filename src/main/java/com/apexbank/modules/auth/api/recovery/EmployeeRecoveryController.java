package com.apexbank.modules.auth.api.recovery;

import com.apexbank.modules.auth.api.security.AuthRequestBody;
import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.EmployeeRecovery;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.EmployeeRecoveryHttpEnabled;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(path = "/api/v1/auth/employee", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeRecoveryHttpEnabled.class)
class EmployeeRecoveryController {
    private final EmployeeRecovery recovery;
    private final OtpClientIpResolver clientIp;

    EmployeeRecoveryController(EmployeeRecovery recovery, OtpClientIpResolver clientIp) {
        this.recovery = recovery;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/forgot-user-id", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<EmployeeRecovery.Challenge> forgotUserId(@RequestBody JsonNode body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireFields(body, 1);
        return challenge(recovery.forgotUserId(requiredString(body, "email"), clientIp.resolve(request)));
    }

    @PostMapping(path = "/forgot-password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<EmployeeRecovery.Challenge> forgotPassword(@RequestBody JsonNode body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireFields(body, 1);
        return challenge(recovery.forgotPassword(requiredString(body, "loginId"), clientIp.resolve(request)));
    }

    @PostMapping("/recovery/challenges/{challengeId}/resend")
    ResponseEntity<EmployeeRecovery.Challenge> resend(@PathVariable String challengeId, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuthRequestBody.requireEmpty(request, "The resend endpoint does not accept a request body.");
        return challenge(recovery.resend(ChallengeReferenceParser.parse(challengeId), clientIp.resolve(request)));
    }

    @PostMapping(path = "/recovery/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> verify(@RequestBody JsonNode body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireFields(body, 2);
        recovery.verify(ChallengeReferenceParser.parse(requiredString(body, "challengeId")),
                requiredString(body, "code"), clientIp.resolve(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = "/reset-password", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> resetPassword(@RequestBody JsonNode body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireFields(body, 2);
        recovery.resetPassword(ChallengeReferenceParser.parse(requiredString(body, "challengeId")),
                requiredString(body, "newPassword"), clientIp.resolve(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static ResponseEntity<EmployeeRecovery.Challenge> challenge(EmployeeRecovery.Challenge challenge) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(challenge);
    }

    private static void requireFields(JsonNode body, int count) {
        if (!body.isObject() || body.size() != count) {
            throw invalidBody();
        }
    }

    private static String requiredString(JsonNode body, String field) {
        var value = body.path(field);
        if (!value.isString()) {
            throw invalidBody();
        }
        return value.stringValue();
    }

    private static ApexBankException invalidBody() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid recovery request.");
    }
}

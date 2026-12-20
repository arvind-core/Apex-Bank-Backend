package com.apexbank.modules.auth.api.provisioning;

import com.apexbank.modules.auth.api.security.AuthRequestBody;
import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.ProvisioningStepUpOperations;
import com.apexbank.modules.auth.application.otp.ProvisioningStepUpOperations.Challenge;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent.Operation;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
@RequestMapping(path = "/api/v1/admin/employee-provisioning/step-up", produces = MediaType.APPLICATION_JSON_VALUE)
class ProvisioningStepUpController {
    private final ProvisioningStepUpOperations authorization;
    private final ProvisioningIntent intents;
    private final OtpClientIpResolver clientIp;

    ProvisioningStepUpController(ProvisioningStepUpOperations authorization, ProvisioningIntent intents,
                                OtpClientIpResolver clientIp) {
        this.authorization = authorization;
        this.intents = intents;
        this.clientIp = clientIp;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> start(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody StartRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        Operation operation = operation(body.operation());
        if (operation == Operation.REACTIVATE_MANAGER && request.getQueryString() != null) {
            throw invalid();
        }
        String employeeId = optionalString(body.employeeId());
        var target = target(operation, employeeId == null ? null : reference(employeeId), body);
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(authorization.start(actor, requiredString(body.currentPassword()), target, key, clientIp.resolve(request)));
    }

    private ProvisioningIntent.Target target(Operation operation, UUID employeeId, StartRequest body) {
        if (operation == Operation.REACTIVATE_MANAGER) {
            if (body.loginId() != null || body.employeeNumber() != null || body.fullName() != null || body.email() != null) {
                throw invalid();
            }
            return intents.reactivateManager(employeeId, requiredString(body.reason()));
        }
        if (body.reason() != null) {
            throw invalid();
        }
        return intents.normalize(operation, optionalString(body.loginId()), optionalString(body.employeeNumber()),
                optionalString(body.fullName()), optionalString(body.email()), employeeId);
    }

    @PostMapping(path = "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable("challengeId") String challengeId, @RequestBody VerifyRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(authorization.verify(actor, reference(challengeId), requiredString(body.code()), clientIp.resolve(request)));
    }

    @PostMapping("/{challengeId}/resend")
    ResponseEntity<Challenge> resend(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable("challengeId") String challengeId, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        AuthRequestBody.requireEmpty(request, "The resend endpoint does not accept a request body.");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(authorization.resend(actor, reference(challengeId), clientIp.resolve(request)));
    }

    private static UUID reference(String text) {
        UUID uuid = ChallengeReferenceParser.parse(text);
        if (!uuid.toString().equals(text)) throw invalid();
        return uuid;
    }

    private static Operation operation(JsonNode value) {
        String name = requiredString(value);
        try {
            return Operation.valueOf(name);
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static String optionalString(JsonNode node) {
        return node == null ? null : requiredString(node);
    }

    private static String requiredString(JsonNode node) {
        if (node == null || !node.isString()) throw invalid();
        return node.stringValue();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid provisioning authorization request.");
    }

    record StartRequest(JsonNode operation, JsonNode currentPassword, JsonNode loginId, JsonNode employeeNumber,
                        JsonNode fullName, JsonNode email, JsonNode employeeId, JsonNode reason) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalid(); }
        @Override public String toString() { return "ProvisioningStepUpRequest[REDACTED]"; }
    }

    record VerifyRequest(JsonNode code) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalid(); }
        @Override public String toString() { return "ProvisioningCodeRequest[REDACTED]"; }
    }
}

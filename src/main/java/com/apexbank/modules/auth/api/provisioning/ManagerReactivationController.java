package com.apexbank.modules.auth.api.provisioning;

import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.provisioning.EmployeeProvisioning;
import com.apexbank.modules.auth.application.provisioning.ProvisioningIntent;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.security.ManagerReactivationHttpEnabled;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.apexbank.modules.auth.api.provisioning.EmployeeProvisioningController.canonical;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(ManagerReactivationHttpEnabled.class)
class ManagerReactivationController {
    private final EmployeeProvisioning provisioning;
    private final ProvisioningIntent intents;
    private final OtpClientIpResolver clientIp;

    ManagerReactivationController(EmployeeProvisioning provisioning, ProvisioningIntent intents, OtpClientIpResolver clientIp) {
        this.provisioning = provisioning;
        this.intents = intents;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/api/v1/admin/managers/{managerId}/activation", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<EmployeeProvisioning.Created> reactivate(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String managerId, @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody ActivationRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        var target = intents.reactivateManager(canonical(managerId), requiredString(body.reason()));
        var proof = body.verificationChallengeId() == null ? null : canonical(requiredString(body.verificationChallengeId()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(provisioning.reactivateManager(actor, target, key, proof, clientIp.resolve(request)));
    }

    private static String requiredString(JsonNode node) {
        if (node == null || !node.isString()) {
            throw invalid();
        }
        return node.stringValue();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid Manager reactivation request.");
    }

    record ActivationRequest(JsonNode reason, JsonNode verificationChallengeId) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalid(); }
        @Override public String toString() { return "ManagerActivationRequest[REDACTED]"; }
    }
}

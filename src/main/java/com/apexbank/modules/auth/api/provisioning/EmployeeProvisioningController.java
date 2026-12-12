package com.apexbank.modules.auth.api.provisioning;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.provisioning.EmployeeProvisioning;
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
@RequestMapping(path = "/api/v1/admin", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
class EmployeeProvisioningController {
    private final EmployeeProvisioning employees;
    private final ProvisioningIntent intents;
    private final OtpClientIpResolver clientIp;

    EmployeeProvisioningController(EmployeeProvisioning employees, ProvisioningIntent intents, OtpClientIpResolver clientIp) {
        this.employees = employees;
        this.intents = intents;
        this.clientIp = clientIp;
    }

    @PostMapping("/managers")
    ResponseEntity<EmployeeProvisioning.Created> manager(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody CreateRequest body, HttpServletRequest request) {
        return create(Operation.CREATE_MANAGER, actor, key, body, request);
    }

    @PostMapping("/admins")
    ResponseEntity<EmployeeProvisioning.Created> admin(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody CreateRequest body, HttpServletRequest request) {
        return create(Operation.CREATE_ADMIN, actor, key, body, request);
    }

    @PostMapping("/employees/{employeeId}/invitation/reissue")
    ResponseEntity<Void> reissue(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String employeeId, @RequestHeader(name = "Idempotency-Key", required = false) String key,
            @RequestBody ReissueRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var target = intents.normalize(Operation.REISSUE_INVITATION, null, null, null, null, canonical(employeeId));
        employees.reissue(actor, target, key, proof(body.verificationChallengeId()), clientIp.resolve(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private ResponseEntity<EmployeeProvisioning.Created> create(Operation operation, AuthenticatedIdentity actor,
            String key, CreateRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var target = intents.normalize(operation, text(body.loginId()), text(body.employeeNumber()),
                text(body.fullName()), text(body.email()), null);
        UUID proof = proof(body.verificationChallengeId());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(employees.create(actor, target, key, proof, clientIp.resolve(request)));
    }

    private static UUID proof(JsonNode node) {
        if (node == null) {
            return null;
        }
        return canonical(text(node));
    }

    static UUID canonical(String reference) {
        UUID uuid = ChallengeReferenceParser.parse(reference);
        if (!uuid.toString().equals(reference)) throw invalid();
        return uuid;
    }

    private static String text(JsonNode node) {
        if (node == null || !node.isString()) throw invalid();
        return node.stringValue();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid employee provisioning request.");
    }

    record ReissueRequest(JsonNode verificationChallengeId) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalid(); }
        @Override public String toString() { return "EmployeeInvitationReissueRequest[REDACTED]"; }
    }

    record CreateRequest(JsonNode loginId, JsonNode employeeNumber, JsonNode fullName, JsonNode email,
                         JsonNode verificationChallengeId) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalid(); }
        @Override public String toString() { return "EmployeeProvisioningRequest[REDACTED]"; }
    }
}

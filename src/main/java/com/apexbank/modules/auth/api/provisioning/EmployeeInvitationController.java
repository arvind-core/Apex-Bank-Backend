package com.apexbank.modules.auth.api.provisioning;

import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.provisioning.EmployeeInvitationAcceptance;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.EmployeeAuthHttpEnabled;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(EmployeeAuthHttpEnabled.class)
class EmployeeInvitationController {
    private final EmployeeInvitationAcceptance acceptance;
    private final OtpClientIpResolver clientIp;

    EmployeeInvitationController(EmployeeInvitationAcceptance acceptance, OtpClientIpResolver clientIp) {
        this.acceptance = acceptance;
        this.clientIp = clientIp;
    }

    @PostMapping(path = "/api/v1/auth/employee/accept-invitation", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> accept(@RequestBody AcceptanceRequest body, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        acceptance.accept(EmployeeProvisioningController.canonical(text(body.invitationReference())),
                text(body.invitationSecret()), text(body.newPassword()), clientIp.resolve(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static String text(JsonNode field) {
        if (field == null || !field.isString()) {
            throw invalid();
        }
        return field.stringValue();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid employee invitation request.");
    }

    record AcceptanceRequest(JsonNode invitationReference, JsonNode invitationSecret, JsonNode newPassword) {
        @JsonAnySetter void rejectUnknown(String name, JsonNode value) { throw invalid(); }
        @Override public String toString() { return "EmployeeInvitationAcceptanceRequest[REDACTED]"; }
    }
}

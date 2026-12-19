package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.customer.application.profile.CustomerProfileChanges;
import com.apexbank.modules.customer.domain.profile.ProfileChanges;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/customer-profile-change-requests", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomerProfileController.HttpEnabled.class)
@RequiredArgsConstructor
class ProfileChangeRequestController {
    private final CustomerProfileChanges changes;
    private final JsonMapper json;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CustomerProfileChanges.Details> submit(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request, InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var body = CustomerPatchBody.readObject(json, input, ProfileChangeRequestController::invalid);
        if (!body.propertyNames().equals(Set.of("branchId", "changes", "reason"))) {
            throw invalid();
        }
        var result = changes.submit(actor, uuid(body.get("branchId")), proposed(body.get("changes")),
                requiredText(body.get("reason")), key);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping("/{requestId}")
    ResponseEntity<CustomerProfileChanges.Details> read(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                        @PathVariable UUID requestId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(changes.read(actor, requestId));
    }

    @DeleteMapping("/{requestId}")
    ResponseEntity<Void> cancel(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID requestId,
                                HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        changes.cancel(actor, requestId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static ProfileChanges proposed(JsonNode node) {
        if (!node.isObject() || node.isEmpty() || !Set.of("fullName", "address").containsAll(node.propertyNames())) {
            throw invalid();
        }
        String name = node.has("fullName") ? requiredText(node.get("fullName")) : null;
        return new ProfileChanges(name, node.has("address") ? address(node.get("address")) : null);
    }

    private static ProfileChanges.Address address(JsonNode node) {
        if (!node.isObject() || !Set.of("line1", "line2", "city", "state", "postalCode", "country").containsAll(node.propertyNames())) {
            throw invalid();
        }
        JsonNode line2 = node.get("line2");
        return new ProfileChanges.Address(requiredText(node.get("line1")),
                line2 == null || line2.isNull() ? null : requiredText(line2),
                requiredText(node.get("city")), requiredText(node.get("state")),
                requiredText(node.get("postalCode")), requiredText(node.get("country")));
    }

    private static String requiredText(JsonNode node) {
        if (node == null || !node.isString()) {
            throw invalid();
        }
        return node.stringValue();
    }

    private static UUID uuid(JsonNode value) {
        String text = requiredText(value);
        try {
            UUID id = UUID.fromString(text);
            if (id.toString().equalsIgnoreCase(text)) {
                return id;
            }
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        throw invalid();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid profile change request.");
    }
}

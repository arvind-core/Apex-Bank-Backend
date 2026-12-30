package com.apexbank.modules.account.api.profile;

import com.apexbank.modules.account.application.mapping.ReplaceMobileNumber;
import com.apexbank.modules.account.application.mapping.ReplaceMobileNumber.Proposal;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/customers/me/mobile-number/change", produces = MediaType.APPLICATION_JSON_VALUE,
        consumes = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(MobileNumberChangeController.HttpEnabled.class)
@RequiredArgsConstructor
class MobileNumberChangeController {
    private final ReplaceMobileNumber mobile;
    private final Environment environment;
    private final JsonMapper json;

    @PostMapping("/challenges")
    ResponseEntity<ReplaceMobileNumber.Verification> start(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request, InputStream input) {
        var body = read(request, input, Set.of("mobileNumber", "confirmScheduledPaymentDeletion"));
        var result = mobile.start(actor, proposal(body), key, AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping("/challenges/{challengeId}/verify")
    ResponseEntity<CustomerAccountOtp.Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable UUID challengeId, @RequestHeader(name = "Idempotency-Key", required = false) String key,
            HttpServletRequest request, InputStream input) {
        var body = read(request, input, Set.of("mobileNumber", "confirmScheduledPaymentDeletion", "code"));
        if (!body.path("code").isString()) {
            throw invalid();
        }
        var result = mobile.verify(actor, proposal(body), key, challengeId, body.path("code").stringValue(),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping
    ResponseEntity<ReplaceMobileNumber.Result> complete(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request, InputStream input) {
        var body = read(request, input, Set.of("mobileNumber", "confirmScheduledPaymentDeletion", "verificationChallengeId"));
        var result = mobile.complete(actor, proposal(body), key, reference(body.get("verificationChallengeId")),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    private JsonNode read(HttpServletRequest request, InputStream input, Set<String> fields) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        try {
            JsonNode body = json.readTree(input);
            if (body != null && body.isObject() && fields.containsAll(body.propertyNames())) {
                return body;
            }
        } catch (JacksonException malformed) {
            throw invalid();
        }
        throw invalid();
    }

    private static Proposal proposal(JsonNode body) {
        var confirmation = body.get("confirmScheduledPaymentDeletion");
        if (confirmation != null && !confirmation.isBoolean()) {
            throw invalid();
        }
        var number = body.path("mobileNumber");
        return new Proposal(number.isString() ? number.stringValue() : null,
                confirmation != null && confirmation.booleanValue());
    }

    private static UUID reference(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isString()) {
            String text = node.stringValue();
            try {
                UUID id = UUID.fromString(text);
                if (id.toString().equalsIgnoreCase(text)) {
                    return id;
                }
            } catch (IllegalArgumentException malformed) {
                throw invalid();
            }
        }
        throw invalid();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid mobile-number change request.");
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerMobileNumberChange(context.getEnvironment());
        }
    }
}

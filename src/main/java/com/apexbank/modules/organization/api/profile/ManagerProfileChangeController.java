package com.apexbank.modules.organization.api.profile;

import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Decision;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Details;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Filter;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Page;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.RequestType;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest.Status;
import com.apexbank.modules.organization.application.management.ManagerProfileChangeReviews;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/manager/branches/{branchId}/profile-change-requests", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(ManagerProfileChangeController.HttpEnabled.class)
@RequiredArgsConstructor
class ManagerProfileChangeController {
    private static final Set<String> FILTERS = Set.of("status", "customerId", "requestType", "from", "until", "page", "pageSize", "sort");

    private final ManagerProfileChangeReviews reviews;
    private final JsonMapper json;

    @GetMapping
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID branchId,
                              @RequestParam MultiValueMap<String, String> params) {
        return ok(reviews.list(actor, branchId, filters(params)));
    }

    @GetMapping("/{requestId}")
    ResponseEntity<Details> detail(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID branchId,
                                  @PathVariable UUID requestId, HttpServletRequest request) {
        if (request.getQueryString() != null) {
            throw invalid();
        }
        return ok(reviews.detail(actor, branchId, requestId));
    }

    @PostMapping(path = "/{requestId}/approval", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Details> decide(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable UUID branchId,
                                   @PathVariable UUID requestId, @RequestHeader(name = "Idempotency-Key", required = false) String key,
                                   HttpServletRequest request, InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        Decision decision;
        String reason;
        try {
            var body = json.readTree(input);
            if (body == null || !body.isObject() || !Set.of("decision", "reason").containsAll(body.propertyNames())
                    || !body.path("decision").isString()) {
                throw invalid();
            }
            decision = Decision.valueOf(body.path("decision").stringValue());
            var note = body.get("reason");
            if (note != null && !note.isNull() && !note.isString()) {
                throw invalid();
            }
            reason = note == null || note.isNull() ? null : note.stringValue();
        } catch (JacksonException | IllegalArgumentException badInput) {
            throw invalid();
        }
        return ok(reviews.decide(actor, branchId, requestId, decision, reason, key));
    }

    private static Filter filters(MultiValueMap<String, String> params) {
        if (!FILTERS.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        try {
            String order = params.getFirst("sort");
            if (order != null && !order.equals("createdAt,asc") && !order.equals("createdAt,desc")) {
                throw invalid();
            }
            return new Filter(parse(params, "status", Status::valueOf), parse(params, "customerId", UUID::fromString),
                    parse(params, "requestType", RequestType::valueOf), parse(params, "from", OffsetDateTime::parse),
                    parse(params, "until", OffsetDateTime::parse), number(params, "page", 0), number(params, "pageSize", 20),
                    "createdAt,asc".equals(order));
        } catch (IllegalArgumentException | DateTimeParseException badInput) {
            throw invalid();
        }
    }

    private static <T> T parse(MultiValueMap<String, String> params, String key, java.util.function.Function<String, T> parser) {
        String value = params.getFirst(key);
        return value == null ? null : parser.apply(value);
    }

    private static int number(MultiValueMap<String, String> params, String key, int fallback) {
        Integer value = parse(params, key, Integer::valueOf);
        return value == null ? fallback : value;
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid profile review request.");
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}

package com.apexbank.modules.card.api;

import com.apexbank.modules.card.application.DebitCardLimits;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.api.DebitCardRequest.*;

@RestController
@RequestMapping(path = "/api/v1/manager/branches/{branchId}/debit-card-limit-requests",
        produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(ManagerDebitCardLimitsController.HttpEnabled.class)
@RequiredArgsConstructor
class ManagerDebitCardLimitsController {
    private static final Set<String> FILTERS = Set.of("customerId", "cardId", "status", "from", "until",
            "page", "pageSize", "sort");
    private final DebitCardLimits limits;
    private final JsonMapper json;

    @GetMapping
    ResponseEntity<DebitCardLimits.Results> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                 @PathVariable String branchId,
                                                 @RequestParam MultiValueMap<String, String> params) {
        if (!FILTERS.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        try {
            String customer = params.getFirst("customerId");
            String card = params.getFirst("cardId");
            String status = params.getFirst("status");
            Instant from = instant(params.getFirst("from"), "0001-01-01T00:00:00Z");
            Instant until = instant(params.getFirst("until"), "9999-12-31T23:59:59Z");
            int page = integer(params.getFirst("page"), 0);
            int size = integer(params.getFirst("pageSize"), 20);
            if (size == 0 || size > 100 || !until.isAfter(from)) {
                throw invalid();
            }
            return response(limits.list(actor, uuid(branchId), customer == null ? null : uuid(customer),
                    card == null ? null : uuid(card), status == null ? null : enumValue(Status.class, status),
                    from, until, PageRequest.of(page, size, sort(params.getFirst("sort")))));
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
    }

    @GetMapping("/{requestId}")
    ResponseEntity<DebitCardLimits.Details> details(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                   @PathVariable String branchId, @PathVariable String requestId,
                                                   HttpServletRequest request) {
        if (request.getQueryString() != null) {
            throw invalid();
        }
        return response(limits.details(actor, uuid(branchId), uuid(requestId)));
    }

    @PostMapping(path = "/{requestId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<DebitCardLimits.Details> decide(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  @PathVariable String branchId, @PathVariable String requestId,
                                                  HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("decision", "approvedLimit", "reason"), false);
        return response(limits.decide(actor, uuid(branchId), uuid(requestId),
                enumValue(DebitCardLimits.Decision.class, text(body, "decision")),
                body.hasNonNull("approvedLimit") ? amount(body, "approvedLimit") : null,
                optionalText(body, "reason"), key(request)));
    }

    private static Instant instant(String value, String fallback) {
        return Instant.parse(value == null ? fallback : value);
    }

    private static Sort sort(String value) {
        if (value == null) {
            return Sort.by(Sort.Direction.DESC, "createdAt", "id");
        }
        String[] fields = value.split(",", -1);
        if (fields.length != 2 || !Set.of("createdAt", "validTill").contains(fields[0])) {
            throw invalid();
        }
        return Sort.by(Sort.Direction.fromString(fields[1]), fields[0], "id");
    }

    private static <T> ResponseEntity<T> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var environment = context.getEnvironment();
            return AuthHttpActivation.customerAccounts(environment) && AuthHttpActivation.organization(environment);
        }
    }
}

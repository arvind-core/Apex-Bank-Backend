package com.apexbank.modules.card.api;

import com.apexbank.modules.card.application.CreditCardApplications.Decision;
import com.apexbank.modules.card.application.CreditCardLimits;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.api.DebitCardRequest.*;

@RestController
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardsController.HttpEnabled.class)
@RequiredArgsConstructor
class CreditCardLimitsController {
    private static final String CUSTOMER = "/credit-cards/{cardId}/limit-requests";
    private static final String MANAGER = "/manager/branches/{branchId}/card-limit-requests";
    private static final Set<String> FILTERS = Set.of("status", "from", "until", "page", "pageSize", "sort");

    private final CreditCardLimits limits;
    private final Environment environment;
    private final JsonMapper json;

    @PostMapping(path = CUSTOMER, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> change(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                             HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("requestedLimit", "reason", "verificationChallengeId"), false);
        return switch (limits.submit(actor, uuid(cardId), limit(body, "requestedLimit"), reason(body),
                optionalUuid(body, "verificationChallengeId"), key(request),
                AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case CreditCardLimits.Outcome changed -> response(
                    changed.request() == null ? HttpStatus.OK : HttpStatus.CREATED, changed);
            case CreditCardLimits.Pending pending -> response(HttpStatus.ACCEPTED, pending.verification());
        };
    }

    @GetMapping(CUSTOMER)
    ResponseEntity<CreditCardLimits.Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                               @PathVariable String cardId, @RequestParam MultiValueMap<String, String> params) {
        return response(HttpStatus.OK, limits.list(actor, uuid(cardId), filter(params, false)));
    }

    @GetMapping(CUSTOMER + "/{requestId}")
    ResponseEntity<CreditCardLimits.Detail> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                 @PathVariable String cardId, @PathVariable String requestId) {
        return response(HttpStatus.OK, limits.get(actor, uuid(cardId), uuid(requestId)));
    }

    @GetMapping(MANAGER)
    ResponseEntity<CreditCardLimits.Page> managerList(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                      @PathVariable String branchId, @RequestParam MultiValueMap<String, String> params) {
        var query = filter(params, true);
        String customerId = params.getFirst("customerId");
        String cardId = params.getFirst("cardId");
        return response(HttpStatus.OK, limits.managerList(actor, uuid(branchId), customerId == null ? null : uuid(customerId),
                cardId == null ? null : uuid(cardId), query));
    }

    @GetMapping(MANAGER + "/{requestId}")
    ResponseEntity<CreditCardLimits.Detail> managerGet(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                       @PathVariable String branchId, @PathVariable String requestId) {
        return response(HttpStatus.OK, limits.managerGet(actor, uuid(branchId), uuid(requestId)));
    }

    @PostMapping(path = MANAGER + "/{requestId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CreditCardLimits.Detail> decide(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                    @PathVariable String branchId, @PathVariable String requestId,
                                                    HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("decision", "approvedLimit", "reason"), false);
        return response(HttpStatus.OK, limits.decide(actor, uuid(branchId), uuid(requestId),
                enumValue(Decision.class, text(body, "decision")), body.hasNonNull("approvedLimit") ? limit(body, "approvedLimit") : null,
                reason(body), key(request)));
    }

    private static Money limit(JsonNode body, String field) {
        try {
            return Money.positive(amount(body, field));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static String reason(JsonNode body) {
        String reason = optionalText(body, "reason");
        if (reason != null && (reason.isBlank() || reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl))) {
            throw invalid();
        }
        return reason;
    }

    private static CreditCardLimits.Filter filter(MultiValueMap<String, String> params, boolean manager) {
        if (params.entrySet().stream().anyMatch(entry -> entry.getValue().size() != 1
                || !FILTERS.contains(entry.getKey()) && !(manager && Set.of("customerId", "cardId").contains(entry.getKey())))) {
            throw invalid();
        }
        try {
            var from = Instant.parse(Objects.requireNonNullElse(params.getFirst("from"), "0001-01-01T00:00:00Z"));
            var until = Instant.parse(Objects.requireNonNullElse(params.getFirst("until"), "9999-12-31T23:59:59Z"));
            String[] sort = Objects.requireNonNullElse(params.getFirst("sort"), "createdAt,desc").split(",", -1);
            int size = integer(params.getFirst("pageSize"), 20);
            if (!from.isBefore(until) || size < 1 || size > 100 || sort.length != 2 || !Set.of("createdAt", "validTill").contains(sort[0])) {
                throw invalid();
            }
            String status = params.getFirst("status");
            return new CreditCardLimits.Filter(from, until, status == null ? null : enumValue(Status.class, status).name(),
                    PageRequest.of(integer(params.getFirst("page"), 0), size, Sort.by(Sort.Direction.fromString(sort[1]), sort[0], "id")));
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
    }

    private static <T> ResponseEntity<T> response(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }
}

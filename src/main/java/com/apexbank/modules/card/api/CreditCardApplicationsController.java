package com.apexbank.modules.card.api;

import com.apexbank.modules.card.application.CreditCardApplications;
import com.apexbank.modules.card.domain.CreditCardApplication.Status;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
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

import static com.apexbank.modules.card.api.DebitCardRequest.enumValue;
import static com.apexbank.modules.card.api.DebitCardRequest.integer;
import static com.apexbank.modules.card.api.DebitCardRequest.invalid;
import static com.apexbank.modules.card.api.DebitCardRequest.key;
import static com.apexbank.modules.card.api.DebitCardRequest.optionalText;
import static com.apexbank.modules.card.api.DebitCardRequest.read;
import static com.apexbank.modules.card.api.DebitCardRequest.text;
import static com.apexbank.modules.card.api.DebitCardRequest.uuid;

@RestController
@RequestMapping(path = "/api/v1", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardsController.HttpEnabled.class)
@RequiredArgsConstructor
class CreditCardApplicationsController {
    private static final String APPLICATIONS = "/credit-card-applications";
    private static final String REVIEW = "/manager/branches/{branchId}" + APPLICATIONS;
    private static final Set<String> FILTERS = Set.of("status", "from", "until", "page", "pageSize", "sort");

    private final CreditCardApplications applications;
    private final JsonMapper json;

    @PostMapping(path = APPLICATIONS, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CreditCardApplications.Details> submit(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                           HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("branchId"), false);
        var submitted = applications.submit(actor, uuid(text(body, "branchId")), key(request));
        return ResponseEntity.created(URI.create("/api/v1" + APPLICATIONS + "/" + submitted.applicationId()))
                .cacheControl(CacheControl.noStore()).body(submitted);
    }

    @GetMapping(APPLICATIONS)
    ResponseEntity<CreditCardApplications.Results> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                        @RequestParam MultiValueMap<String, String> params) {
        var filters = filters(params, false);
        return response(applications.list(actor, filters.status(), filters.from(), filters.until(), filters.page()));
    }

    @GetMapping(APPLICATIONS + "/{applicationId}")
    ResponseEntity<CreditCardApplications.Details> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                        @PathVariable String applicationId) {
        return response(applications.get(actor, uuid(applicationId)));
    }

    @GetMapping(REVIEW)
    ResponseEntity<CreditCardApplications.Results> managerList(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                               @PathVariable String branchId,
                                                               @RequestParam MultiValueMap<String, String> params) {
        var filters = filters(params, true);
        return response(applications.managerList(actor, uuid(branchId), filters.customer(), filters.status(),
                filters.from(), filters.until(), filters.page()));
    }

    @GetMapping(REVIEW + "/{applicationId}")
    ResponseEntity<CreditCardApplications.Details> managerGet(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                               @PathVariable String branchId, @PathVariable String applicationId) {
        return response(applications.managerGet(actor, uuid(branchId), uuid(applicationId)));
    }

    @PostMapping(path = REVIEW + "/{applicationId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CreditCardApplications.Details> decide(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                            @PathVariable String branchId, @PathVariable String applicationId,
                                                            HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("decision", "reason"), false);
        String reason = optionalText(body, "reason");
        if (reason != null && (reason.isBlank() || reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl))) {
            throw invalid();
        }
        return response(applications.decide(actor, uuid(branchId), uuid(applicationId),
                enumValue(CreditCardApplications.Decision.class, text(body, "decision")), reason));
    }

    private static Filters filters(MultiValueMap<String, String> params, boolean manager) {
        if (params.entrySet().stream().anyMatch(entry -> entry.getValue().size() != 1
                || !FILTERS.contains(entry.getKey()) && !(manager && entry.getKey().equals("customerId")))) {
            throw invalid();
        }
        try {
            String status = params.getFirst("status");
            String customer = params.getFirst("customerId");
            Instant from = Instant.parse(Objects.requireNonNullElse(params.getFirst("from"), "0001-01-01T00:00:00Z"));
            Instant until = Instant.parse(Objects.requireNonNullElse(params.getFirst("until"), "9999-12-31T23:59:59Z"));
            int size = integer(params.getFirst("pageSize"), 20);
            if (!from.isBefore(until) || size < 1 || size > 100) {
                throw invalid();
            }
            String[] sort = Objects.requireNonNullElse(params.getFirst("sort"), "createdAt,desc").split(",", -1);
            if (sort.length != 2 || !Set.of("createdAt", "validTill").contains(sort[0])) {
                throw invalid();
            }
            var page = PageRequest.of(integer(params.getFirst("page"), 0),
                    size, Sort.by(Sort.Direction.fromString(sort[1]), sort[0], "id"));
            return new Filters(customer == null ? null : uuid(customer),
                    status == null ? null : enumValue(Status.class, status).name(), from, until, page);
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private record Filters(UUID customer, String status, Instant from, Instant until, PageRequest page) {}
}

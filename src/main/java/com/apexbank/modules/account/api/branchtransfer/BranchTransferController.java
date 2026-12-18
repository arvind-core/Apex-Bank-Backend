package com.apexbank.modules.account.api.branchtransfer;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Details;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Filter;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.Page;
import com.apexbank.modules.account.application.branchtransfer.BranchTransfers;
import com.apexbank.modules.account.application.branchtransfer.BranchTransfers.Decision;
import com.apexbank.modules.account.domain.BranchTransferRequest.Status;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Collections;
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
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class BranchTransferController {
    private static final String CUSTOMER = "/api/v1/branch-transfer-requests";
    private static final String MANAGER = "/api/v1/manager/branches/{branchId}/branch-transfer-requests";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final Set<String> FILTERS = Set.of("accountId", "status", "page", "pageSize", "sort");

    private final BranchTransfers transfers;
    private final JsonMapper json;

    @PostMapping(path = CUSTOMER, consumes = JSON, produces = JSON)
    ResponseEntity<Details> create(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest http, InputStream input) {
        var body = readBody(http, input, Set.of("accountId", "destinationBranchId", "reason"));
        var result = transfers.create(actor, id(text(body, "accountId")), id(text(body, "destinationBranchId")),
                optionalReason(body), key(http));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(result);
    }

    @DeleteMapping(CUSTOMER + "/{requestId}")
    ResponseEntity<Void> cancel(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                @PathVariable String requestId, HttpServletRequest http) {
        AuthBrowserOrigin.requireSameOrigin(http);
        if (http.getQueryString() != null) {
            throw invalid();
        }
        transfers.cancel(actor, id(requestId));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(path = CUSTOMER, produces = JSON)
    ResponseEntity<Page> listCustomer(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                      @RequestParam MultiValueMap<String, String> params) {
        return response(transfers.listCustomer(actor, filter(params)));
    }

    @GetMapping(path = CUSTOMER + "/{requestId}", produces = JSON)
    ResponseEntity<Details> customerDetails(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String requestId) {
        return response(transfers.customerDetails(actor, id(requestId)));
    }

    @GetMapping(path = MANAGER, produces = JSON)
    ResponseEntity<Page> listManager(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String branchId,
                                      @RequestParam MultiValueMap<String, String> params) {
        return response(transfers.listManager(actor, id(branchId), filter(params)));
    }

    @GetMapping(path = MANAGER + "/{requestId}", produces = JSON)
    ResponseEntity<Details> managerDetails(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String branchId,
                                           @PathVariable String requestId) {
        return response(transfers.managerDetails(actor, id(branchId), id(requestId)));
    }

    @PostMapping(path = MANAGER + "/{requestId}/decision", consumes = JSON, produces = JSON)
    ResponseEntity<Details> decide(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String branchId,
                                   @PathVariable String requestId, HttpServletRequest http, InputStream input) {
        var body = readBody(http, input, Set.of("decision", "reason"));
        Decision decision;
        try {
            decision = Decision.valueOf(text(body, "decision"));
        } catch (IllegalArgumentException invalidDecision) {
            throw invalid();
        }
        return response(transfers.decide(actor, id(branchId), id(requestId), decision, optionalReason(body), key(http)));
    }

    private JsonNode readBody(HttpServletRequest request, InputStream input, Set<String> fields) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
            if (body != null && body.isObject() && fields.containsAll(body.propertyNames())) {
                return body;
            }
        } catch (JacksonException malformed) {
            // Client input is omitted from problem details.
        }
        throw invalid();
    }

    private static String text(JsonNode body, String key) {
        var value = body.path(key);
        if (!value.isString()) {
            throw invalid();
        }
        return value.stringValue();
    }

    private static String optionalReason(JsonNode body) {
        return body.hasNonNull("reason") ? text(body, "reason") : null;
    }

    private static String key(HttpServletRequest http) {
        var keys = Collections.list(http.getHeaders("Idempotency-Key"));
        return keys.size() == 1 ? keys.getFirst() : null;
    }

    private static UUID id(String value) {
        if (value != null && value.matches("(?i)[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}")) {
            return UUID.fromString(value);
        }
        throw invalid();
    }

    private static Filter filter(MultiValueMap<String, String> params) {
        if (!FILTERS.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        String account = params.getFirst("accountId");
        String status = params.getFirst("status");
        String sort = params.getFirst("sort");
        if (sort != null && !Set.of("createdAt,asc", "createdAt,desc").contains(sort)) {
            throw invalid();
        }
        try {
            return new Filter(account == null ? null : id(account), status == null ? null : Status.valueOf(status),
                    number(params.getFirst("page"), 0), number(params.getFirst("pageSize"), 20), "createdAt,asc".equals(sort));
        } catch (IllegalArgumentException invalidFilter) {
            throw invalid();
        }
    }

    private static int number(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,5}")) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    private static <T> ResponseEntity<T> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("REQUEST_VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid branch transfer request.");
    }
}

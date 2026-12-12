package com.apexbank.modules.account.api.closure;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.closure.AccountClosures.Decision;
import com.apexbank.modules.account.application.closure.AccountClosures.Details;
import com.apexbank.modules.account.application.closure.AccountClosures.Results;
import com.apexbank.modules.account.domain.AccountClosureRequest.Status;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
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
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class AccountClosureController {
    private static final String CUSTOMER = "/api/v1/account-closure-requests";
    private static final String MANAGER = "/api/v1/manager/branches/{branchId}/account-closure-requests";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final Set<String> CUSTOMER_FILTERS = Set.of("accountId", "status", "page", "pageSize");
    private static final Set<String> MANAGER_FILTERS = Set.of("accountId", "customerId", "status", "page", "pageSize", "sort");

    private final AccountClosures closures;

    @PostMapping(path = CUSTOMER, consumes = JSON, produces = JSON)
    ResponseEntity<Details> create(@AuthenticationPrincipal AuthenticatedIdentity actor, @RequestBody Create request,
                                   HttpServletRequest http) {
        if (request.accountId() == null) {
            throw invalid();
        }
        var result = closures.create(actor, request.accountId(), request.reason(), key(http));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(result);
    }

    @DeleteMapping(CUSTOMER + "/{requestId}")
    ResponseEntity<Void> cancel(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                @PathVariable String requestId, HttpServletRequest http) {
        AuthBrowserOrigin.requireSameOrigin(http);
        closures.cancel(actor, id(requestId));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(path = CUSTOMER, produces = JSON)
    ResponseEntity<Results> listCustomer(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                         @RequestParam MultiValueMap<String, String> params) {
        var filter = Filter.read(params, CUSTOMER_FILTERS);
        return response(closures.listCustomer(actor, filter.accountId(), filter.status(), filter.page()));
    }

    @GetMapping(path = CUSTOMER + "/{requestId}", produces = JSON)
    ResponseEntity<Details> customerDetails(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                            @PathVariable String requestId) {
        return response(closures.customerDetails(actor, id(requestId)));
    }

    @GetMapping(path = MANAGER, produces = JSON)
    ResponseEntity<Results> listManager(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String branchId,
                                        @RequestParam MultiValueMap<String, String> params) {
        var filter = Filter.read(params, MANAGER_FILTERS);
        return response(closures.listManager(actor, id(branchId), filter.customerId(), filter.accountId(), filter.status(), filter.page()));
    }

    @GetMapping(path = MANAGER + "/{requestId}", produces = JSON)
    ResponseEntity<Details> managerDetails(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                           @PathVariable String branchId, @PathVariable String requestId) {
        return response(closures.managerDetails(actor, id(branchId), id(requestId)));
    }

    @PostMapping(path = MANAGER + "/{requestId}/decision", consumes = JSON, produces = JSON)
    ResponseEntity<Details> decide(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String branchId,
                                   @PathVariable String requestId, @RequestBody Review review, HttpServletRequest http) {
        if (review.decision() == null) {
            throw invalid();
        }
        return response(closures.decide(actor, id(branchId), id(requestId), review.decision(), review.reason(), key(http)));
    }

    private static String key(HttpServletRequest http) {
        AuthBrowserOrigin.requireSameOrigin(http);
        var keys = Collections.list(http.getHeaders("Idempotency-Key"));
        return keys.size() == 1 ? keys.getFirst() : null;
    }

    private static UUID id(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.toString().equalsIgnoreCase(value)) {
                return parsed;
            }
        } catch (IllegalArgumentException invalidId) {
            throw invalid();
        }
        throw invalid();
    }

    private static <T> ResponseEntity<T> response(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("REQUEST_VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account closure request.");
    }

    record Create(UUID accountId, String reason) {}

    record Review(Decision decision, String reason) {}

    private record Filter(UUID accountId, UUID customerId, Status status, PageRequest page) {
        static Filter read(MultiValueMap<String, String> params, Set<String> allowed) {
            if (!allowed.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
                throw invalid();
            }
            try {
                String account = params.getFirst("accountId");
                String customer = params.getFirst("customerId");
                String status = params.getFirst("status");
                int number = number(params.getFirst("page"), 0);
                int size = number(params.getFirst("pageSize"), 20);
                if (size > 100) {
                    throw invalid();
                }
                return new Filter(account == null ? null : id(account), customer == null ? null : id(customer),
                        status == null ? null : Status.valueOf(status),
                        PageRequest.of(number, size, sort(params.getFirst("sort"))));
            } catch (IllegalArgumentException invalidParameter) {
                throw invalid();
            }
        }

        private static int number(String value, int fallback) {
            if (value == null) {
                return fallback;
            }
            if (!value.matches("[0-9]{1,10}")) {
                throw invalid();
            }
            return Integer.parseInt(value);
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
    }
}

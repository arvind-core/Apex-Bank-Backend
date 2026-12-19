package com.apexbank.modules.organization.api.funding;

import com.apexbank.modules.finance.application.central.ReadBranchMovements;
import com.apexbank.modules.organization.application.funding.BranchFundingRequests;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Created;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Page;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Request;
import com.apexbank.modules.organization.application.funding.DecideBranchFunding;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.organization.api.funding.FundingRequestInput.*;

@RestController
@RequestMapping(produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(BranchFundingController.HttpEnabled.class)
@RequiredArgsConstructor
class BranchFundingController {
    private static final String MANAGER = "/api/v1/manager/branches/{branchId}/funding-requests";
    private static final String ADMIN = "/api/v1/admin/funding-requests";

    private final BranchFundingRequests funding;
    private final DecideBranchFunding decisions;
    private final JsonMapper json;

    @PostMapping(path = MANAGER, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Created> create(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
                                   HttpServletRequest request, @RequestParam MultiValueMap<String, String> query,
                                   InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireEmpty(query);
        var body = readCreate(json, input);
        var created = funding.create(identity, id(branchId), idempotencyKey(request), body.requestedAmount(), body.reason());
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(created);
    }

    @GetMapping(MANAGER)
    ResponseEntity<Page> managerList(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
                                     HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ok(funding.managerList(identity, id(branchId), page(query, false)));
    }

    @GetMapping(MANAGER + "/{requestId}")
    ResponseEntity<Request> managerDetail(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String branchId,
                                          @PathVariable String requestId, HttpServletRequest request,
                                          @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireEmpty(query);
        return ok(funding.managerDetail(identity, id(branchId), id(requestId)));
    }

    @GetMapping("/api/v1/manager/branches/{branchId}/financial-movements")
    ResponseEntity<ReadBranchMovements.Page> managerMovements(@AuthenticationPrincipal AuthenticatedIdentity identity,
            @PathVariable String branchId, HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ok(funding.managerMovements(identity, id(branchId), movements(query)));
    }

    @GetMapping(ADMIN)
    ResponseEntity<Page> adminList(@AuthenticationPrincipal AuthenticatedIdentity identity, HttpServletRequest request,
                                   @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ok(funding.adminList(identity, page(query, true)));
    }

    @GetMapping(ADMIN + "/{requestId}")
    ResponseEntity<Request> adminDetail(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String requestId,
                                        HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireEmpty(query);
        return ok(funding.adminDetail(identity, id(requestId)));
    }

    @PostMapping(path = ADMIN + "/{requestId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Request> decide(@AuthenticationPrincipal AuthenticatedIdentity identity, @PathVariable String requestId,
                                   HttpServletRequest request, @RequestParam MultiValueMap<String, String> query,
                                   InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        requireEmpty(query);
        var body = readDecision(json, input);
        var result = decisions.decide(identity, id(requestId), idempotencyKey(request), body.decision(),
                body.approvedAmount(), body.reason());
        if (result.shortfall()) {
            throw new ApexBankException("INSUFFICIENT_CENTRAL_LEDGER_FUNDS", HttpStatus.CONFLICT,
                    "Central Ledger funds are insufficient for the approved amount.");
        }
        return ok(result.request());
    }

    private static <T> ResponseEntity<T> ok(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}

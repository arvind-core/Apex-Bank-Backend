package com.apexbank.modules.loan.api;

import com.apexbank.modules.loan.application.LoanApplications.Filters;
import com.apexbank.modules.loan.application.LoanApplications.Sort;
import com.apexbank.modules.loan.application.LoanReviews;
import com.apexbank.modules.loan.domain.LoanApplication.Status;
import com.apexbank.modules.loan.domain.LoanApplication.Decision;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import tools.jackson.databind.json.JsonMapper;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

@RestController
@RequestMapping(path = "/api/v1/manager/branches/{branchId}/loan-applications", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LoanReviewsController.Enabled.class)
@RequiredArgsConstructor
class LoanReviewsController {
    private final LoanReviews reviews;
    private final JsonMapper json;

    @GetMapping
    ResponseEntity<LoanReviews.ReviewPage> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                @PathVariable String branchId,
                                                @RequestParam MultiValueMap<String, String> params) {
        filters(params, Set.of("status", "customerId", "loanProductId", "from", "until", "page", "pageSize", "sort"));
        try {
            var sort = switch (Objects.requireNonNullElse(params.getFirst("sort"), "createdAt,desc")) {
                case "createdAt,desc" -> Sort.NEWEST;
                case "createdAt,asc" -> Sort.OLDEST;
                case "validTill,asc" -> Sort.EARLIEST_DEADLINE;
                case "validTill,desc" -> Sort.LATEST_DEADLINE;
                default -> throw invalid();
            };
            String customer = params.getFirst("customerId");
            String product = params.getFirst("loanProductId");
            String status = params.getFirst("status");
            Instant from = LoanApplicationsController.date(params.getFirst("from"), "0001-01-01T00:00:00Z");
            Instant until = LoanApplicationsController.date(params.getFirst("until"), "9999-12-31T23:59:59Z");
            var criteria = new Filters(product == null ? null : uuid(product), status == null ? null : Status.valueOf(status),
                    from, until, pageValue(params.getFirst("page"), 0), pageValue(params.getFirst("pageSize"), 20), sort);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(reviews.list(actor, uuid(branchId), customer == null ? null : uuid(customer), criteria));
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
    }

    @GetMapping("/{applicationId}")
    ResponseEntity<LoanReviews.ReviewDetails> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  @PathVariable String branchId, @PathVariable String applicationId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(reviews.get(actor, uuid(branchId), uuid(applicationId)));
    }

    @PostMapping(path = "/{applicationId}/decision", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoanReviews.ReviewDetails> decide(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                       @PathVariable String branchId, @PathVariable String applicationId,
                                                       HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("decision", "reason", "approvedAmount"));
        Decision decision;
        try {
            decision = Decision.valueOf(text(body, "decision"));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        var review = new LoanReviews.ReviewRequest(decision, body.has("approvedAmount") ? decimal(body, "approvedAmount", 2) : null,
                body.has("reason") ? text(body, "reason") : null);
        var result = reviews.decide(actor, uuid(branchId), uuid(applicationId), review, key(request));
        if (result.insufficientBranchFunds()) {
            throw new ApexBankException("INSUFFICIENT_BRANCH_FUNDS", HttpStatus.CONFLICT,
                    "Branch Funds are insufficient. Submit a new decision after funding is available.");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    static class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerAccounts(context.getEnvironment())
                    && AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}

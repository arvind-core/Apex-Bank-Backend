package com.apexbank.modules.loan.api;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.loan.application.LoanApplications;
import com.apexbank.modules.loan.application.LoanApplications.Submission;
import com.apexbank.modules.loan.application.LoanApplications.DestinationChange;
import com.apexbank.modules.loan.domain.LoanApplication.Status;
import com.apexbank.modules.loan.domain.LoanApplicationDetails;
import com.apexbank.modules.loan.application.LoanApplications.Filters;
import com.apexbank.modules.loan.application.LoanApplications.Sort;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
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
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

@RestController
@RequestMapping(path = "/api/v1/loan-applications", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LoanProductsController.CustomerEnabled.class)
@RequiredArgsConstructor
class LoanApplicationsController {
    private static final String APPLICATION_PATH = "/api/v1/loan-applications/";
    private static final String DESTINATION = "/{applicationId}/disbursement-account";
    private static final String DESTINATION_CHALLENGES = DESTINATION + "/challenges";
    private static final String SUBMISSION_CHALLENGES = "/disbursement-account-challenges";
    private static final Set<String> SUBMIT = Set.of("loanProductId", "branchId", "disbursementAccountId", "requestedAmount",
            "requestedTenureMonths", "previewedProductVersion", "automaticEmiConsent", "verificationChallengeId");
    private static final Set<String> START = Set.of("loanProductId", "branchId", "disbursementAccountId", "requestedAmount",
            "requestedTenureMonths", "previewedProductVersion", "automaticEmiConsent");
    private static final Set<String> VERIFY = Set.of("loanProductId", "branchId", "disbursementAccountId", "requestedAmount",
            "requestedTenureMonths", "previewedProductVersion", "automaticEmiConsent", "code");

    private final LoanApplications applications;
    private final JsonMapper json;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoanApplicationDetails> submit(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, SUBMIT);
        var submission = submission(body);
        UUID challenge = optionalUuid(body, "verificationChallengeId");
        if (challenge != null && submission.accountId() == null) {
            throw invalid();
        }
        var result = applications.submit(actor, submission, key(request), challenge);
        return ResponseEntity.created(URI.create(APPLICATION_PATH + result.applicationId()))
                .cacheControl(CacheControl.noStore()).body(result);
    }

    @GetMapping
    ResponseEntity<LoanApplications.ApplicationPage> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                          @RequestParam MultiValueMap<String, String> params) {
        filters(params, Set.of("status", "loanProductId", "createdFrom", "createdTo", "page", "pageSize", "sort"));
        try {
            var sort = switch (Objects.requireNonNullElse(params.getFirst("sort"), "createdAt,desc")) {
                case "createdAt,desc" -> Sort.NEWEST;
                case "createdAt,asc" -> Sort.OLDEST;
                case "validTill,asc" -> Sort.EARLIEST_DEADLINE;
                case "validTill,desc" -> Sort.LATEST_DEADLINE;
                default -> throw invalid();
            };
            String product = params.getFirst("loanProductId");
            String status = params.getFirst("status");
            var filter = new Filters(product == null ? null : uuid(product), status == null ? null : Status.valueOf(status),
                    date(params.getFirst("createdFrom"), "0001-01-01T00:00:00Z"),
                    date(params.getFirst("createdTo"), "9999-12-31T23:59:59Z"), pageValue(params.getFirst("page"), 0),
                    pageValue(params.getFirst("pageSize"), 20), sort);
            return response(applications.list(actor, filter));
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
    }

    @GetMapping("/{applicationId}")
    ResponseEntity<LoanApplicationDetails> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                               @PathVariable String applicationId) {
        return response(applications.get(actor, uuid(applicationId)));
    }

    @PostMapping("/{applicationId}/cancellation")
    ResponseEntity<LoanApplicationDetails> cancel(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  @PathVariable String applicationId, HttpServletRequest request,
                                                  InputStream input) throws IOException {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null || input.read() != -1) {
            throw invalid();
        }
        return response(applications.cancel(actor, uuid(applicationId), key(request)));
    }

    @RestController
    @RequestMapping(path = "/api/v1/loan-applications", produces = MediaType.APPLICATION_JSON_VALUE)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @Conditional(ProofEnabled.class)
    @RequiredArgsConstructor
    static class Proof {
        private final LoanApplications applications;
        private final JsonMapper json;
        private final Environment environment;

        @PostMapping(path = SUBMISSION_CHALLENGES, consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<CustomerAccountOtp.Challenge> start(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                           HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, START);
            var proof = applications.startSubmissionProof(actor, submission(body), key(request),
                    AuthHttpActivation.requireDirectClientIp(environment, request));
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(proof);
        }

        @PostMapping(path = SUBMISSION_CHALLENGES + "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<CustomerAccountOtp.Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                            @PathVariable String challengeId, HttpServletRequest request,
                                                            InputStream input) {
            var body = read(json, request, input, VERIFY);
            return response(applications.verifySubmissionProof(actor, submission(body), key(request), uuid(challengeId),
                    text(body, "code"), AuthHttpActivation.requireDirectClientIp(environment, request)));
        }

        @PutMapping(path = DESTINATION, consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<LoanApplicationDetails> changeDestination(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                                  @PathVariable String applicationId,
                                                                  HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, Set.of("accountId", "automaticEmiConsent", "verificationChallengeId"));
            return response(applications.changeDestination(actor, destination(applicationId, body), key(request),
                    optionalUuid(body, "verificationChallengeId")));
        }

        @PostMapping(path = DESTINATION_CHALLENGES, consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<CustomerAccountOtp.Challenge> startDestination(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                                       @PathVariable String applicationId,
                                                                       HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, Set.of("accountId", "automaticEmiConsent"));
            var proof = applications.startDestinationProof(actor, destination(applicationId, body), key(request),
                    AuthHttpActivation.requireDirectClientIp(environment, request));
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(proof);
        }

        @PostMapping(path = DESTINATION_CHALLENGES + "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<CustomerAccountOtp.Challenge> verifyDestination(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                                        @PathVariable String applicationId,
                                                                        @PathVariable String challengeId,
                                                                        HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, Set.of("accountId", "automaticEmiConsent", "code"));
            return response(applications.verifyDestinationProof(actor, destination(applicationId, body), key(request),
                    uuid(challengeId), text(body, "code"), AuthHttpActivation.requireDirectClientIp(environment, request)));
        }
    }

    private static DestinationChange destination(String applicationId, JsonNode body) {
        return new DestinationChange(uuid(applicationId), uuid(text(body, "accountId")),
                Boolean.TRUE.equals(optionalFlag(body, "automaticEmiConsent")));
    }

    private static Submission submission(JsonNode body) {
        return new Submission(uuid(text(body, "loanProductId")), uuid(text(body, "branchId")),
                optionalUuid(body, "disbursementAccountId"), decimal(body, "requestedAmount", 2),
                integer(body, "requestedTenureMonths"),
                body.has("previewedProductVersion") ? longValue(body, "previewedProductVersion") : null,
                Boolean.TRUE.equals(optionalFlag(body, "automaticEmiConsent")));
    }

    private static UUID optionalUuid(JsonNode body, String field) {
        return body.has(field) ? uuid(text(body, field)) : null;
    }

    private static Instant date(String input, String fallback) {
        var value = Instant.parse(Objects.requireNonNullElse(input, fallback));
        if (value.isBefore(Instant.parse("0001-01-01T00:00:00Z")) || value.isAfter(Instant.parse("9999-12-31T23:59:59Z"))) {
            throw invalid();
        }
        return value;
    }

    private static <T> ResponseEntity<T> response(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    static class ProofEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerAccountVerification(context.getEnvironment());
        }
    }
}

package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.application.DebitCardConfiguration.EffectiveLoanValidityPolicy;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.loan.domain.LoanApplication;
import com.apexbank.modules.loan.domain.LoanApplicationDetails;
import com.apexbank.modules.loan.domain.LoanProduct;
import com.apexbank.modules.loan.domain.LoanTerms;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationRepository;
import com.apexbank.modules.loan.infrastructure.persistence.LoanProductRepository;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.trustscore.application.query.CurrentTrustScore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class LoanApplications {
    static final String SUBMIT = "SUBMIT_LOAN_APPLICATION";
    private static final Duration REQUEST_REPLAY_RETENTION = Duration.ofDays(91);
    private static final String CHANGE_DESTINATION = "CHANGE_LOAN_DISBURSEMENT_ACCOUNT";
    private static final String CANCEL = "CANCEL_LOAN_APPLICATION";

    private final ManagerBranchAccess branches;
    private final AccountAccess accounts;
    private final CurrentTrustScore scores;
    private final LoanProductRepository products;
    private final LoanApplicationRepository applications;
    private final LoanApplicationReadStore reads;
    private final DebitCardConfiguration configuration;
    private final ObjectProvider<CustomerAccountOtp> otpProvider;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final EntityManager records;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional
    public LoanApplicationDetails submit(AuthenticatedIdentity actor, Submission request, String key, UUID challenge) {
        boolean activeBranch = branches.lockReviewBranch(request.branchId());
        UUID owner = accounts.lockCustomer(actor);
        var fingerprint = request.fingerprint();
        var retained = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), SUBMIT), key,
                fingerprint, REQUEST_REPLAY_RETENTION, () -> {
                    if (!activeBranch) {
                        throw ineligible();
                    }
                    var checked = prepare(owner, request);
                    discardExpiredOrReject(owner, request.productId());
                    Instant now = now();
                    if (request.accountId() != null) {
                        otp().consumeLoanMandate(actor, request.productId(), fingerprint, key,
                                submissionBinding(owner, request.accountId(), fingerprint, key, checked), challenge);
                    }
                    var validity = Duration.ofDays(checked.validity().policy().applicationValidityDays());
                    var application = LoanApplication.submit(owner, checked.product(), request.branchId(), request.accountId(),
                            checked.amount(), request.months(), checked.eligibility().age(), checked.eligibility().score(),
                            checked.validity().version(), validity, now);
                    applications.saveAndFlush(application);
                    record(actor, application, "LOAN_APPLICATION_SUBMITTED");
                    return snapshot(application, checked.product().getTerms(), now);
                });
        return json.readValue(retained.payload(), LoanApplicationDetails.class);
    }

    public CustomerAccountOtp.Challenge startSubmissionProof(AuthenticatedIdentity actor, Submission request,
                                                              String key, String ip) {
        requireMandate(request);
        RequestFingerprint fingerprint = request.fingerprint();
        return otp().startLoanMandate(actor, request.productId(), fingerprint, key, ip, () -> lockBranch(request.branchId()),
                () -> lockSubmissionBinding(actor, request, key, fingerprint));
    }

    public CustomerAccountOtp.Challenge verifySubmissionProof(AuthenticatedIdentity actor, Submission request,
                                                               String key, UUID challenge, String code, String ip) {
        requireMandate(request);
        RequestFingerprint fingerprint = request.fingerprint();
        return otp().verifyLoanMandate(actor, request.productId(), challenge, code, ip, () -> lockBranch(request.branchId()),
                () -> lockSubmissionBinding(actor, request, key, fingerprint));
    }

    private String lockSubmissionBinding(AuthenticatedIdentity actor, Submission request, String key,
                                         RequestFingerprint fingerprint) {
        UUID owner = accounts.lockCustomer(actor);
        return submissionBinding(owner, request.accountId(), fingerprint, key, prepare(owner, request));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LoanApplicationDetails get(AuthenticatedIdentity actor, UUID applicationId) {
        return reads.find(accounts.requireReadableCustomer(actor), applicationId, now()).orElseThrow(LoanApplications::notFound);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ApplicationPage list(AuthenticatedIdentity actor, Filters filters) {
        UUID owner = accounts.requireReadableCustomer(actor);
        if (filters.page() < 0 || filters.page() > 10_000 || filters.pageSize() < 1 || filters.pageSize() > 100
                || !filters.createdFrom().isBefore(filters.createdTo())) {
            throw invalid();
        }
        var matched = reads.list(owner, now(), filters);
        return new ApplicationPage(matched.stream().limit(filters.pageSize()).toList(), filters.page(), filters.pageSize(),
                matched.size() > filters.pageSize());
    }

    @Transactional
    public LoanApplicationDetails cancel(AuthenticatedIdentity actor, UUID applicationId, String key) {
        UUID owner = accounts.lockCustomer(actor);
        var fingerprint = RequestFingerprint.builder(CANCEL).uuid("applicationId", applicationId).build();
        var retained = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), CANCEL), key,
                fingerprint, LoanProducts.RETENTION, () -> {
                    var application = applications.lockOwned(applicationId, owner).orElseThrow(LoanApplications::notFound);
                    Instant now = now();
                    if (!application.cancellableAt(now)) {
                        throw new ApexBankException("LOAN_APPLICATION_NOT_CANCELLABLE", HttpStatus.CONFLICT,
                                "The application is no longer cancellable.");
                    }
                    application.cancel(now);
                    record(actor, application, "LOAN_APPLICATION_CANCELLED");
                    return snapshot(application, reads.frozenTerms(application.getLoanProductId(), application.getProductVersion()), now);
                });
        return json.readValue(retained.payload(), LoanApplicationDetails.class);
    }

    @Transactional
    public LoanApplicationDetails changeDestination(AuthenticatedIdentity actor, DestinationChange request,
                                                     String key, UUID challenge) {
        UUID branch = reads.branchForUser(actor.userId(), request.applicationId()).orElse(null);
        boolean activeBranch = branch != null && branches.lockReviewBranch(branch);
        UUID owner = accounts.lockCustomer(actor);
        var fingerprint = request.fingerprint();
        var retained = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), CHANGE_DESTINATION), key,
                fingerprint, REQUEST_REPLAY_RETENTION, () -> {
                    var destination = prepareDestination(owner, branch, activeBranch, request);
                    var application = destination.application();
                    String binding = destinationBinding(application, request.accountId(), fingerprint, key);
                    otp().consumeLoanMandate(actor, application.getId(), fingerprint, key, binding, challenge);
                    Instant now = now();
                    requireChangeable(application, now);
                    if (!request.accountId().equals(application.getDisbursementAccountId())) {
                        var previous = mandateAuditState(application);
                        application.changeDestination(request.accountId(), now);
                        audit.recordActorEvent(actor.userId(), "CUSTOMER", branch, "LOAN_DISBURSEMENT_ACCOUNT_CHANGED",
                                "LOAN_APPLICATION", application.getId().toString(), previous,
                                mandateAuditState(application), null);
                    }
                    return snapshot(application, destination.terms(), now);
                });
        return json.readValue(retained.payload(), LoanApplicationDetails.class);
    }

    public CustomerAccountOtp.Challenge startDestinationProof(AuthenticatedIdentity actor, DestinationChange request,
                                                               String key, String ip) {
        UUID branch = reads.branchForUser(actor.userId(), request.applicationId()).orElse(null);
        return otp().startLoanMandate(actor, request.applicationId(), request.fingerprint(), key, ip,
                () -> lockDestinationBranch(branch), () -> lockDestinationBinding(actor, branch, request, key));
    }

    public CustomerAccountOtp.Challenge verifyDestinationProof(AuthenticatedIdentity actor, DestinationChange request,
                                                                String key, UUID challenge, String code, String ip) {
        UUID branch = reads.branchForUser(actor.userId(), request.applicationId()).orElse(null);
        return otp().verifyLoanMandate(actor, request.applicationId(), challenge, code, ip,
                () -> lockDestinationBranch(branch), () -> lockDestinationBinding(actor, branch, request, key));
    }

    private String lockDestinationBinding(AuthenticatedIdentity actor, UUID branch, DestinationChange request, String key) {
        UUID owner = accounts.lockCustomer(actor);
        var prepared = prepareDestination(owner, branch, true, request);
        return destinationBinding(prepared.application(), request.accountId(), request.fingerprint(), key);
    }

    private PreparedDestination prepareDestination(UUID owner, UUID branch, boolean activeBranch, DestinationChange request) {
        var visible = reads.find(owner, request.applicationId(), now()).orElseThrow(LoanApplications::notFound);
        if (!visible.branchId().equals(branch)) {
            throw new ApexBankException("CONCURRENT_LOAN_OPERATION", HttpStatus.CONFLICT,
                    "The loan review branch changed. Try again with the current branch.");
        }
        if (!activeBranch) {
            throw ineligible();
        }
        requireDestination(owner, branch, request.accountId());
        eligibility(owner, visible.terms());
        var application = applications.lockOwned(request.applicationId(), owner).orElseThrow(LoanApplications::notFound);
        if (!branch.equals(application.getBranchId())) {
            throw new ApexBankException("CONCURRENT_LOAN_OPERATION", HttpStatus.CONFLICT,
                    "The loan review branch changed. Try again with the current branch.");
        }
        requireChangeable(application, now());
        if (application.isReplacementRequired() && request.accountId().equals(application.getDisbursementAccountId())) {
            throw invalidDestination();
        }
        return new PreparedDestination(application, visible.terms());
    }

    private String destinationBinding(LoanApplication application, UUID account, RequestFingerprint request, String key) {
        var binding = RequestFingerprint.builder("LoanDestinationMandate").uuid("customerId", application.getCustomerId())
                .uuid("branchId", application.getBranchId()).uuid("productId", application.getLoanProductId())
                .longValue("productVersion", application.getProductVersion())
                .decimal("amount", application.getRequestedAmount()).longValue("months", application.getRequestedTenureMonths())
                .longValue("destinationRevision", application.getDestinationRevision())
                .text("applicationStatus", application.getStatus().name()).text("validTill", application.getValidTill().toString())
                .text("request", request.digest()).text("key", IdempotencyService.digestKey(key));
        if (application.getStatus() != LoanApplication.Status.ACCEPTED_AWAITING_FUNDS) {
            binding.text("applicationUpdatedAt", application.getUpdatedAt().toString());
        }
        if (application.getOfferId() != null) {
            binding.uuid("offerId", application.getOfferId()).decimal("approvedAmount", application.getApprovedAmount());
        }
        if (application.getReviewRelocationId() != null) {
            binding.uuid("reviewRelocationId", application.getReviewRelocationId());
        }
        addRoutingRevision(binding, application.getCustomerId(), account);
        return binding.build().digest();
    }

    private static void requireChangeable(LoanApplication application, Instant now) {
        if (!application.destinationChangeAllowedAt(now)) {
            throw new ApexBankException("LOAN_APPLICATION_ALREADY_RESOLVED", HttpStatus.CONFLICT,
                    "The application can no longer change its disbursement account.");
        }
    }

    private void lockDestinationBranch(UUID branch) {
        if (branch == null) {
            throw notFound();
        }
        lockBranch(branch);
    }

    private Prepared prepare(UUID owner, Submission request) {
        var product = products.lockForSubmission(request.productId()).filter(LoanProduct::isActive)
                .orElseThrow(() -> new ApexBankException("LOAN_PRODUCT_NOT_AVAILABLE", HttpStatus.NOT_FOUND,
                        "The selected loan product is unavailable."));
        if (request.previewedVersion() != null && request.previewedVersion() != product.getVersion()) {
            throw new ApexBankException("CONFIGURATION_VERSION_CONFLICT", HttpStatus.CONFLICT,
                    "The loan product changed since it was previewed.");
        }
        var validity = configuration.loanValidity();
        if (request.accountId() == null) {
            if (!accounts.hasActiveAccountInBranch(owner, request.branchId())) {
                throw ineligible();
            }
        } else {
            requireMandate(request);
            requireDestination(owner, request.branchId(), request.accountId());
        }
        var eligible = eligibility(owner, product.getTerms());
        var quote = LoanProducts.quote(product.getTerms(), request.amount(), request.months(),
                LocalDate.ofInstant(now(), LoanProducts.BUSINESS_ZONE));
        return new Prepared(product, quote.grossAmount(), eligible, validity);
    }

    private Eligibility eligibility(UUID owner, LoanTerms terms) {
        var customer = records.find(Customer.class, owner);
        int score = scores.lock(owner).orElse(0);
        LocalDate date = LocalDate.ofInstant(now(), LoanProducts.BUSINESS_ZONE);
        int age = Period.between(customer.getDateOfBirth(), date).getYears();
        if (!terms.permitsApplicant(age, score)) {
            throw ineligible();
        }
        return new Eligibility(age, score);
    }

    private void requireDestination(UUID owner, UUID branch, UUID accountId) {
        if (!accounts.lockLoanDestination(owner, branch, accountId)) {
            throw invalidDestination();
        }
    }

    private void discardExpiredOrReject(UUID owner, UUID product) {
        applications.lockActive(owner, product).ifPresent(existing -> {
            if (!existing.expiredAt(now())) {
                throw new ApexBankException("ACTIVE_LOAN_APPLICATION_EXISTS", HttpStatus.CONFLICT,
                        "You already have an active application for this product.");
            }
            audit.recordSystemEvent("LOAN_APPLICATION_EXPIRED", "LOAN_APPLICATION", existing.getId().toString());
            applications.delete(existing);
            applications.flush();
        });
    }

    private String submissionBinding(UUID owner, UUID account, RequestFingerprint fingerprint, String key, Prepared checked) {
        var binding = RequestFingerprint.builder("LoanSubmissionMandate").uuid("customerId", owner)
                .longValue("productVersion", checked.product().getVersion())
                .longValue("validityPolicyVersion", checked.validity().version())
                .text("request", fingerprint.digest()).text("key", IdempotencyService.digestKey(key));
        addRoutingRevision(binding, owner, account);
        return binding.build().digest();
    }

    private void addRoutingRevision(RequestFingerprint.Builder binding, UUID owner, UUID account) {
        long revision = accounts.lockRoutingRevision(owner, account);
        if (revision > 0) {
            binding.longValue("accountRoutingRevision", revision);
        }
    }

    private void lockBranch(UUID branch) {
        if (!branches.lockReviewBranch(branch)) {
            throw ineligible();
        }
    }

    private void record(AuthenticatedIdentity actor, LoanApplication application, String event) {
        audit.recordActorEvent(actor.userId(), "CUSTOMER", application.getBranchId(), event, "LOAN_APPLICATION",
                application.getId().toString());
    }

    private static AuditState mandateAuditState(LoanApplication application) {
        UUID destination = application.getDisbursementAccountId();
        return destination == null ? null : AuditState.loanMandate(destination, application.getDestinationRevision());
    }

    private Snapshot snapshot(LoanApplication application, LoanTerms terms, Instant now) {
        return new Snapshot(application.getId(), json.writeValueAsString(LoanApplicationDetails.from(application, terms, now)));
    }

    private CustomerAccountOtp otp() {
        var otp = otpProvider.getIfAvailable();
        if (otp == null) {
            throw new ApexBankException("OTP_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Loan mandate verification is temporarily unavailable.");
        }
        return otp;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static void requireMandate(Submission request) {
        if (request.accountId() == null || !request.automaticEmiConsent()) {
            throw invalid();
        }
    }

    private static ApexBankException notFound() {
        return new ApexBankException("LOAN_APPLICATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Loan application was not found.");
    }

    private static ApexBankException ineligible() {
        return new ApexBankException("LOAN_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "You do not currently satisfy the loan product or review branch requirements.");
    }

    private static ApexBankException invalidDestination() {
        return new ApexBankException("INVALID_PAYMENT_ACCOUNT", HttpStatus.UNPROCESSABLE_CONTENT,
                "Select an eligible active account you own in the review branch.");
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid loan application request.");
    }

    public record Submission(UUID productId, UUID branchId, UUID accountId, BigDecimal amount, int months,
                             Long previewedVersion, boolean automaticEmiConsent) {
        public Submission {
            if (previewedVersion != null && previewedVersion < 1 || accountId == null && automaticEmiConsent) {
                throw invalid();
            }
        }

        private RequestFingerprint fingerprint() {
            var result = RequestFingerprint.builder(SUBMIT).uuid("productId", productId).uuid("branchId", branchId)
                    .decimal("amount", amount).longValue("tenureMonths", months).bool("automaticEmiConsent", automaticEmiConsent);
            if (accountId == null) {
                result.absent("accountId");
            } else {
                result.uuid("accountId", accountId);
            }
            if (previewedVersion == null) {
                result.absent("previewedVersion");
            } else {
                result.longValue("previewedVersion", previewedVersion);
            }
            return result.build();
        }
    }

    public record DestinationChange(UUID applicationId, UUID accountId, boolean automaticEmiConsent) {
        public DestinationChange {
            if (accountId == null || !automaticEmiConsent) {
                throw invalid();
            }
        }

        private RequestFingerprint fingerprint() {
            return RequestFingerprint.builder(CHANGE_DESTINATION).uuid("applicationId", applicationId)
                    .uuid("accountId", accountId).bool("automaticEmiConsent", automaticEmiConsent).build();
        }
    }

    private record PreparedDestination(LoanApplication application, LoanTerms terms) {}

    public record Filters(UUID productId, LoanApplication.Status status, Instant createdFrom, Instant createdTo,
                          int page, int pageSize, Sort sort) {}

    public enum Sort { NEWEST, OLDEST, EARLIEST_DEADLINE, LATEST_DEADLINE }

    public record ApplicationPage(List<LoanApplicationDetails> content, int page, int pageSize, boolean hasNext) {}
    private record Eligibility(int age, int score) {}
    private record Prepared(LoanProduct product, BigDecimal amount, Eligibility eligibility,
                            EffectiveLoanValidityPolicy validity) {}
}

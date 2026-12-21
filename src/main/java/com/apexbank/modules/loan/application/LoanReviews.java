package com.apexbank.modules.loan.application;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting.InsufficientFunds;
import com.apexbank.modules.loan.domain.LoanRepaymentSchedule;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.loan.domain.LoanApplication;
import com.apexbank.modules.loan.domain.LoanApplication.Decision;
import com.apexbank.modules.loan.domain.LoanApplication.Status;
import com.apexbank.modules.loan.domain.LoanTerms;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore.ReviewRow;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationRepository;
import com.apexbank.modules.loan.infrastructure.persistence.LoanProductRepository;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.trustscore.application.query.CurrentTrustScore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.apexbank.shared.notification.NotificationType;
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
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class LoanReviews {
    private static final String REVIEW = "REVIEW_LOAN_APPLICATION";
    private static final Duration RETENTION = Duration.ofDays(91);

    private final ManagerBranchAccess branches;
    private final AccountAccess accounts;
    private final CurrentTrustScore scores;
    private final LoanApplicationRepository applications;
    private final LoanApplicationReadStore reads;
    private final LoanProductRepository products;
    private final LoanContracts contracts;
    private final IdempotencyService idempotency;
    private final DebitCardConfiguration configuration;
    private final AuditRecorder audit;
    private final EntityManager records;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReviewPage list(AuthenticatedIdentity actor, UUID branch, UUID customer, LoanApplications.Filters filters) {
        branches.requireAuthorizedBranch(actor, branch);
        if (filters.page() < 0 || filters.page() > 10_000 || filters.pageSize() < 1 || filters.pageSize() > 100
                || !filters.createdFrom().isBefore(filters.createdTo())) {
            throw invalid();
        }
        Instant now = now();
        var rows = reads.listAtBranch(branch, customer, now, filters);
        return new ReviewPage(rows.stream().limit(filters.pageSize()).map(row -> details(row, now)).toList(),
                filters.page(), filters.pageSize(), rows.size() > filters.pageSize());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReviewDetails get(AuthenticatedIdentity actor, UUID branch, UUID id) {
        branches.requireAuthorizedBranch(actor, branch);
        return readDetails(branch, id, now());
    }

    @Transactional
    public ReviewDetails decide(AuthenticatedIdentity actor, UUID branch, UUID id, ReviewRequest request, String key) {
        UUID manager = branches.lockAuthorizedBranch(actor, branch);
        UUID owner = applications.findApplicant(id, branch).orElseThrow(LoanReviews::notFound);
        var applicant = records.find(Customer.class, owner);
        var user = records.find(UserAccount.class, applicant.getUserAccountId(), LockModeType.PESSIMISTIC_WRITE);
        records.refresh(applicant, LockModeType.PESSIMISTIC_WRITE);
        var application = applications.lockOwned(id, owner)
                .filter(row -> branch.equals(row.getBranchId())).orElseThrow(LoanReviews::notFound);
        var fingerprint = request.fingerprint(branch, id);
        var saved = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), REVIEW), key,
                fingerprint, RETENTION, () -> {
                    Instant checkedAt = now();
                    requirePending(application, checkedAt);
                    if (request.decision() == Decision.REJECT) {
                        application.reject(manager, request.reason(), checkedAt);
                    } else {
                        var quote = validateApproval(application, applicant, user, request);
                        boolean affordable = contracts.affordable(application, quote.grossAmount());
                        Instant reviewedAt = now();
                        requirePending(application, reviewedAt);
                        if (!affordable) {
                            var current = readDetails(branch, id, now());
                            var unavailable = new ReviewDetails(current.review(), current.requestedPreview(), current.revisedPreview(), true);
                            return new Snapshot(id, json.writeValueAsString(unavailable));
                        }
                        if (request.decision() == Decision.APPROVE) {
                            var frozen = reads.frozenTerms(application.getLoanProductId(), application.getProductVersion());
                            var result = contracts.originate(application, frozen, quote.grossAmount(), manager, request.reason(), actor, reviewedAt);
                            if (result instanceof InsufficientFunds) {
                                throw new IllegalStateException("Locked branch funds changed within the same review");
                            }
                        } else {
                            var validity = configuration.loanValidity();
                            application.offer(manager, request.reason(), quote.grossAmount(), validity.version(),
                                    Duration.ofDays(validity.policy().revisedOfferValidityDays()), reviewedAt);
                        }
                    }
                    applications.flush();
                    var outcome = application.getOfferId() == null ? AuditState.status(application.getStatus().name())
                            : AuditState.loanOffer(application.getCustomerId(), application.getOfferId(),
                                    application.getApprovedAmount(), application.getValidTill());
                    String action = switch (request.decision()) {
                        case REJECT -> "LOAN_APPLICATION_REJECTED";
                        case APPROVE -> "LOAN_APPLICATION_APPROVED";
                        case APPROVE_WITH_DIFFERENT_AMOUNT -> "LOAN_OFFER_ISSUED";
                    };
                    var type = application.getOfferId() == null ? NotificationType.LOAN_APPLICATION_DECIDED
                            : NotificationType.LOAN_OFFER_REVISED;
                    UUID reference = application.getOfferId() == null ? id : application.getOfferId();
                    audit.recordActorOutcome(actor.userId(), actor.role(), branch, action, "LOAN_APPLICATION",
                            id.toString(), AuditState.status(Status.PENDING_REVIEW.name()), outcome, request.reason(),
                            AuditCommunication.customer(type, application.getCustomerId(), reference));
                    return new Snapshot(id, json.writeValueAsString(readDetails(branch, id, now())));
                });
        return json.readValue(saved.payload(), ReviewDetails.class);
    }

    private LoanRepaymentSchedule validateApproval(LoanApplication application, Customer applicant, UserAccount user, ReviewRequest request) {
        var requested = application.getRequestedAmount();
        var amount = request.approvedAmount() == null ? requested : request.approvedAmount();
        if ((amount.compareTo(requested) == 0) != (request.decision() == Decision.APPROVE)) {
            throw invalid();
        }

        if (user.getRole() != UserRole.CUSTOMER || user.getStatus() != UserAccountStatus.ACTIVE) {
            throw ineligible();
        }

        var current = products.lockForSubmission(application.getLoanProductId()).filter(product -> product.isActive())
                .orElseThrow(() -> new ApexBankException("LOAN_PRODUCT_NOT_AVAILABLE", HttpStatus.CONFLICT,
                        "The loan product is no longer available for approval."));
        LoanTerms frozen = reads.frozenTerms(application.getLoanProductId(), application.getProductVersion());
        if (application.getMandateVerifiedAt() == null || !accounts.lockLoanDestination(applicant.getId(),
                application.getBranchId(), application.getDisbursementAccountId())) {
            throw new ApexBankException("INVALID_PAYMENT_ACCOUNT", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The customer must verify an eligible disbursement account before approval.");
        }
        int score = scores.lock(applicant.getId()).orElse(0);
        LocalDate date = businessDate(now());
        int age = Period.between(applicant.getDateOfBirth(), date).getYears();
        if (!frozen.permitsApplicant(age, score) || !current.getTerms().permitsApplicant(age, score)) {
            throw ineligible();
        }
        int months = application.getRequestedTenureMonths();
        if (!current.getTerms().permitsAmount(amount) || !current.getTerms().permitsTenure(months)) {
            throw new ApexBankException("LOAN_APPROVAL_POLICY_CONFLICT", HttpStatus.CONFLICT,
                    "The requested approval amount or tenure is outside current lending limits. Review the application under current policy.");
        }
        return LoanProducts.quote(frozen, amount, months, date);
    }

    private static void requirePending(LoanApplication application, Instant now) {
        if (!application.cancellableAt(now)) {
            throw new ApexBankException("LOAN_APPLICATION_ALREADY_RESOLVED", HttpStatus.CONFLICT,
                    "The application is no longer open for review.");
        }
    }

    private ReviewDetails readDetails(UUID branch, UUID id, Instant now) {
        return details(reads.findAtBranch(branch, id, now).orElseThrow(LoanReviews::notFound), now);
    }

    private static ReviewDetails details(ReviewRow row, Instant now) {
        var application = row.application();
        var requested = preview(application.terms(), application.requestedAmount(), application.requestedTenureMonths(), now);
        var revised = application.review() == null || application.review().approvedAmount() == null ? null
                : preview(application.terms(), application.review().approvedAmount(), application.requestedTenureMonths(), now);
        return new ReviewDetails(row, requested, revised, false);
    }

    private static Preview preview(LoanTerms terms, BigDecimal amount, int months, Instant now) {
        var schedule = LoanProducts.quote(terms, amount, months, businessDate(now));
        return new Preview(schedule.processingFee(), schedule.netProceeds(), schedule.regularEmi(), schedule.finalEmi(),
                schedule.totalInterest(), schedule.totalInstallmentsPayable());
    }

    private static LocalDate businessDate(Instant instant) {
        return LocalDate.ofInstant(instant, LoanProducts.BUSINESS_ZONE);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("LOAN_APPLICATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Loan application was not found.");
    }

    private static ApexBankException ineligible() {
        return new ApexBankException("LOAN_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The applicant does not meet current loan eligibility requirements.");
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid loan review request.");
    }

    public record ReviewRequest(Decision decision, BigDecimal approvedAmount, String reason) {
        public ReviewRequest {
            if (reason != null) {
                reason = reason.strip();
            }
            if (decision == null || (reason != null && (reason.length() > 300 || reason.chars().anyMatch(Character::isISOControl)))
                    || (decision == Decision.REJECT && (approvedAmount != null || reason == null || reason.isBlank()))
                    || (decision == Decision.APPROVE_WITH_DIFFERENT_AMOUNT && approvedAmount == null)
                    || (approvedAmount != null && (approvedAmount.signum() <= 0 || approvedAmount.scale() > 2
                    || approvedAmount.compareTo(BigDecimal.valueOf(10_000_000)) > 0))) {
                throw invalid();
            }
        }

        private RequestFingerprint fingerprint(UUID branch, UUID id) {
            var builder = RequestFingerprint.builder(REVIEW).uuid("branchId", branch).uuid("applicationId", id)
                    .text("decision", decision.name());
            if (approvedAmount == null) {
                builder.absent("approvedAmount");
            } else {
                builder.decimal("approvedAmount", approvedAmount);
            }
            if (reason == null) {
                builder.absent("reason");
            } else {
                builder.text("reason", reason);
            }
            return builder.build();
        }
    }

    public record ReviewDetails(ReviewRow review, Preview requestedPreview, Preview revisedPreview, boolean insufficientBranchFunds) {}
    public record ReviewPage(List<ReviewDetails> content, int page, int pageSize, boolean hasNext) {}
    public record Preview(BigDecimal processingFee, BigDecimal netProceeds, BigDecimal regularEmi, BigDecimal finalEmi,
                          BigDecimal totalInterest, BigDecimal totalInstallmentsPayable) {}
}

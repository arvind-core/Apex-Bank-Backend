package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting.InsufficientFunds;
import com.apexbank.modules.loan.domain.Loan;
import com.apexbank.modules.trustscore.application.query.CurrentTrustScore;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.Period;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.loan.domain.LoanApplication;
import com.apexbank.modules.loan.domain.LoanApplication.Status;
import com.apexbank.modules.loan.domain.LoanApplicationDetails;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationRepository;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class LoanOffers {
    private static final String RESPOND = "RESPOND_TO_LOAN_OFFER";
    private static final Duration RETENTION = Duration.ofDays(91);

    private final ManagerBranchAccess branches;
    private final AccountAccess accounts;
    private final LoanApplicationReadStore reads;
    private final LoanApplicationRepository applications;
    private final LoanContracts contracts;
    private final CurrentTrustScore scores;
    private final EntityManager records;
    private final ObjectProvider<CustomerAccountOtp> otpProvider;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final Clock clock;
    private final JsonMapper json;

    public CustomerAccountOtp.Challenge startProof(AuthenticatedIdentity actor, OfferResponse request, String key, String ip) {
        requireAcceptance(request);
        UUID branch = findBranch(actor, request);
        return otp().startLoanOffer(actor, request.offerId(), request.fingerprint(), key, ip,
                () -> requireActiveBranch(branch), () -> binding(lockOffer(actor, request, branch), request, key));
    }

    public CustomerAccountOtp.Challenge verifyProof(AuthenticatedIdentity actor, OfferResponse request, String key,
                                                     UUID proof, String code, String ip) {
        requireAcceptance(request);
        UUID branch = findBranch(actor, request);
        return otp().verifyLoanOffer(actor, request.offerId(), proof, code, ip,
                () -> requireActiveBranch(branch), () -> binding(lockOffer(actor, request, branch), request, key));
    }

    @Transactional
    public LoanApplicationDetails respond(AuthenticatedIdentity actor, OfferResponse request, String key, UUID proof) {
        UUID branch = findBranch(actor, request);
        boolean activeBranch = branches.lockReviewBranch(branch);
        accounts.lockCustomer(actor);
        var fingerprint = request.fingerprint();
        var saved = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), RESPOND), key, fingerprint, RETENTION, () -> {
            var application = lockOffer(actor, request, branch);
            var terms = reads.frozenTerms(application.getLoanProductId(), application.getProductVersion());
            if (request.decision() == Response.ACCEPT) {
                if (!activeBranch) {
                    throw unavailableBranch();
                }
                var applicant = records.find(Customer.class, application.getCustomerId());
                int score = scores.lock(applicant.getId()).orElse(0);
                if (!terms.permitsApplicant(age(applicant, now()), score)) {
                    throw new ApexBankException("LOAN_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                            "You no longer meet the offer eligibility requirements.");
                }
                otp().consumeLoanOffer(actor, request.offerId(), fingerprint, key, binding(application, request, key), proof);
            }
            var resolvedAt = now();
            requireOpen(application, request.offerId(), resolvedAt);
            application.respondToOffer(request.offerId(), request.decision() == Response.ACCEPT, proof, resolvedAt);
            applications.flush();
            if (request.decision() == Response.ACCEPT) {
                var result = contracts.originate(application, terms, application.getApprovedAmount(), null, null, actor, resolvedAt);
                if (result instanceof InsufficientFunds) {
                    application.deferOrigination(resolvedAt, false);
                }
            }
            audit.recordActorEvent(actor.userId(), actor.role(), branch,
                    request.decision() == Response.ACCEPT ? "LOAN_OFFER_ACCEPTED" : "LOAN_OFFER_DECLINED",
                    "LOAN_APPLICATION", application.getId().toString(), AuditState.status(Status.OFFER_PENDING.name()),
                    AuditState.status(application.getStatus().name()), null);
            return new Snapshot(application.getId(), json.writeValueAsString(LoanApplicationDetails.from(application, terms, resolvedAt)));
        });
        return json.readValue(saved.payload(), LoanApplicationDetails.class);
    }

    private LoanApplication lockOffer(AuthenticatedIdentity actor, OfferResponse request, UUID branch) {
        UUID owner = accounts.lockCustomer(actor);
        var application = applications.lockOwned(request.applicationId(), owner).orElseThrow(LoanOffers::notFound);
        if (!application.getBranchId().equals(branch)) {
            throw new ApexBankException("CONCURRENT_LOAN_OPERATION", HttpStatus.CONFLICT,
                    "The loan review branch changed. Try again with the current branch.");
        }
        requireOpen(application, request.offerId(), now());
        if (request.decision() == Response.ACCEPT && (!request.accountId().equals(application.getDisbursementAccountId())
                || application.getMandateVerifiedAt() == null || !accounts.lockLoanDestination(owner, branch, request.accountId()))) {
            throw new ApexBankException("INVALID_PAYMENT_ACCOUNT", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Verify an eligible account for disbursement and the initial EMI mandate.");
        }
        return application;
    }

    private UUID findBranch(AuthenticatedIdentity actor, OfferResponse request) {
        return reads.branchForUser(actor.userId(), request.applicationId()).orElseThrow(LoanOffers::notFound);
    }

    private void requireActiveBranch(UUID branch) {
        if (!branches.lockReviewBranch(branch)) {
            throw unavailableBranch();
        }
    }

    private static void requireOpen(LoanApplication application, UUID offer, Instant now) {
        if (!offer.equals(application.getOfferId())) {
            throw new ApexBankException("LOAN_OFFER_NOT_AVAILABLE", HttpStatus.CONFLICT, "The loan offer is unavailable.");
        }
        if (application.getStatus() != Status.OFFER_PENDING) {
            throw new ApexBankException("LOAN_OFFER_ALREADY_DECIDED", HttpStatus.CONFLICT, "The loan offer has already been answered.");
        }
        if (application.expiredAt(now)) {
            throw new ApexBankException("LOAN_OFFER_EXPIRED", HttpStatus.CONFLICT, "The loan offer has expired.");
        }
    }

    private String binding(LoanApplication application, OfferResponse request, String key) {
        var binding = RequestFingerprint.builder("LoanOfferAcceptance")
                .uuid("offerId", application.getOfferId()).uuid("customerId", application.getCustomerId())
                .uuid("productId", application.getLoanProductId()).longValue("productVersion", application.getProductVersion())
                .uuid("branchId", application.getBranchId()).decimal("amount", application.getApprovedAmount())
                .longValue("tenureMonths", application.getRequestedTenureMonths())
                .longValue("destinationRevision", application.getDestinationRevision())
                .text("validTill", application.getValidTill().toString())
                .text("request", request.fingerprint().digest()).text("key", IdempotencyService.digestKey(key));
        if (application.getReviewRelocationId() != null) {
            binding.uuid("reviewRelocationId", application.getReviewRelocationId());
        }
        long revision = accounts.lockRoutingRevision(application.getCustomerId(), request.accountId());
        if (revision > 0) {
            binding.longValue("accountRoutingRevision", revision);
        }
        return binding.build().digest();
    }

    private static void requireAcceptance(OfferResponse request) {
        if (request.decision() != Response.ACCEPT) {
            throw invalid();
        }
    }

    private CustomerAccountOtp otp() {
        var otp = otpProvider.getIfAvailable();
        if (otp == null) {
            throw new ApexBankException("OTP_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Loan offer verification is temporarily unavailable.");
        }
        return otp;
    }

    static int age(Customer applicant, Instant at) {
        return Period.between(applicant.getDateOfBirth(), LocalDate.ofInstant(at, Loan.BUSINESS_ZONE)).getYears();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("LOAN_APPLICATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Loan application was not found.");
    }

    private static ApexBankException unavailableBranch() {
        return new ApexBankException("LOAN_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The loan review branch is unavailable.");
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid loan offer response.");
    }

    public enum Response { ACCEPT, DECLINE }

    public record OfferResponse(UUID applicationId, UUID offerId, Response decision, UUID accountId, boolean automaticEmiConsent) {
        public OfferResponse {
            if (applicationId == null || offerId == null || decision == null
                    || (decision == Response.ACCEPT && (accountId == null || !automaticEmiConsent))
                    || (decision == Response.DECLINE && (accountId != null || automaticEmiConsent))) {
                throw invalid();
            }
        }

        private RequestFingerprint fingerprint() {
            var builder = RequestFingerprint.builder(RESPOND).uuid("applicationId", applicationId)
                    .uuid("offerId", offerId).text("decision", decision.name()).bool("automaticEmiConsent", automaticEmiConsent);
            if (accountId == null) {
                builder.absent("accountId");
            } else {
                builder.uuid("accountId", accountId);
            }
            return builder.build();
        }
    }
}

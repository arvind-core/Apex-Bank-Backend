package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardApplication;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.infrastructure.persistence.CreditCardApplicationRepository;
import com.apexbank.modules.card.infrastructure.security.DebitCardSecurity;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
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
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class CreditCardApplications {
    private static final Duration IDEMPOTENCY_RETENTION = Duration.ofDays(1);

    private final AccountAccess accounts;
    private final BankConfigurationService configuration;
    private final ManagerBranchAccess branches;
    private final CreditCardApplicationRepository applications;
    private final DebitCardSecurity security;
    private final AuditRecorder audit;
    private final IdempotencyService idempotency;
    private final EntityManager records;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional
    public Details submit(AuthenticatedIdentity actor, UUID branchId, String key) {
        var request = RequestFingerprint.builder("CreditCardApplication").uuid("branchId", branchId).build();
        // Review and submission acquire the branch before the applicant and their accounts.
        branches.requireActiveBranchForApplication(branchId);
        UUID customerId = accounts.lockCustomer(actor);
        var result = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), "CREDIT_CARD_APPLICATION"),
                key, request, IDEMPOTENCY_RETENTION, () -> submitNew(actor, customerId, branchId));
        return json.readValue(result.payload(), Details.class);
    }

    private Snapshot submitNew(AuthenticatedIdentity actor, UUID customerId, UUID branchId) {
        var now = now();
        CreditCardPolicy policy = configuration.getCreditCardPolicy();
        var customer = records.find(Customer.class, customerId);
        var eligible = requireEligible(customer, branchId, policy, now);
        applications.lockPending(customerId).ifPresent(existing -> {
            if (existing.statusAt(now) == CreditCardApplication.Status.APPLICATION) {
                throw new ApexBankException("ACTIVE_APPLICATION_EXISTS", HttpStatus.CONFLICT,
                        "A credit card application is already pending.");
            }
            existing.expire(now);
            records.flush();
        });
        var application = CreditCardApplication.submit(customerId, branchId, eligible.age(), eligible.score(), now,
                now.plus(Duration.ofHours(policy.applicationValidityHours())));
        applications.saveAndFlush(application);
        audit(actor, application, "CREDIT_CARD_APPLICATION_SUBMITTED");
        return new Snapshot(application.getId(), json.writeValueAsString(details(application, now, false)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Results list(AuthenticatedIdentity actor, String status, Instant from, Instant until, Pageable page) {
        return search(null, accounts.requireReadableCustomer(actor), status, from, until, page, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details get(AuthenticatedIdentity actor, UUID applicationId) {
        return details(applications.findByIdAndCustomerId(applicationId, accounts.requireReadableCustomer(actor))
                .orElseThrow(CreditCardApplications::notFound), now(), false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Results managerList(AuthenticatedIdentity actor, UUID branchId, UUID customerId, String status,
                               Instant from, Instant until, Pageable page) {
        branches.requireAuthorizedBranch(actor, branchId);
        return search(branchId, customerId, status, from, until, page, true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details managerGet(AuthenticatedIdentity actor, UUID branchId, UUID applicationId) {
        branches.requireAuthorizedBranch(actor, branchId);
        return details(applications.findByIdAndBranchId(applicationId, branchId)
                .orElseThrow(CreditCardApplications::notFound), now(), true);
    }

    @Transactional
    public Details decide(AuthenticatedIdentity actor, UUID branchId, UUID applicationId, Decision decision, String reason) {
        UUID manager = branches.lockAuthorizedBranch(actor, branchId);
        UUID customerId = applications.findApplicant(applicationId, branchId).orElseThrow(CreditCardApplications::notFound);
        var applicant = records.find(Customer.class, customerId);
        var user = records.find(UserAccount.class, applicant.getUserAccountId(), LockModeType.PESSIMISTIC_WRITE);
        records.refresh(applicant, LockModeType.PESSIMISTIC_WRITE);
        var application = applications.lockAtBranch(applicationId, branchId).orElseThrow(CreditCardApplications::notFound);
        var now = now();
        switch (application.statusAt(now)) {
            case EXPIRED -> throw new ApexBankException("CREDIT_CARD_APPLICATION_EXPIRED", HttpStatus.CONFLICT,
                    "The credit card application has expired.");
            case APPROVED, REJECTED -> throw new ApexBankException("REQUEST_ALREADY_RESOLVED", HttpStatus.CONFLICT,
                    "The credit card application is already resolved.");
            case APPLICATION -> { }
        }

        CreditCard card = null;
        if (decision == Decision.APPROVE) {
            if (user.getStatus() != UserAccountStatus.ACTIVE) {
                throw ineligible();
            }
            var policy = configuration.getCreditCardPolicy();
            requireEligible(applicant, branchId, policy, now);
            now = now();
            if (application.statusAt(now) == CreditCardApplication.Status.EXPIRED) {
                throw new ApexBankException("CREDIT_CARD_APPLICATION_EXPIRED", HttpStatus.CONFLICT,
                        "The credit card application has expired.");
            }
            card = issue(application, policy, now);
        }
        application.resolve(manager, reason, card, now);
        audit(actor, application, decision == Decision.APPROVE
                ? "CREDIT_CARD_APPLICATION_APPROVED" : "CREDIT_CARD_APPLICATION_REJECTED");
        if (card != null) {
            audit.recordActorEvent(actor.userId(), actor.role(), branchId, "CREDIT_CARD_ISSUED",
                    "CREDIT_CARD", card.getId().toString());
        }
        return details(application, now, true);
    }

    private CreditCard issue(CreditCardApplication application, CreditCardPolicy policy, Instant now) {
        UUID id = UUID.randomUUID();
        UUID customerId = application.getCustomerId();
        var number = security.generateCreditCardNumber(id, customerId);
        var card = CreditCard.issue(id, customerId, application.getBranchId(), number.ciphertext(), number.fingerprint(),
                number.lastFour(), Money.positive(policy.creditLimit().initial()), now,
                now.plus(Duration.ofDays(policy.expiryDays())));
        records.persist(card);
        records.flush();
        records.persist(CreditCardBillingCycle.open(id, LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE),
                policy.billing(), Money.ZERO, now));
        return card;
    }

    private Eligibility requireEligible(Customer customer, UUID branch, CreditCardPolicy policy, Instant now) {
        int age = Period.between(customer.getDateOfBirth(), LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE))
                .getYears();
        UUID customerId = customer.getId();
        int score = records.createQuery("select t.currentScore from TrustScore t where t.customerId = :owner", Integer.class)
                .setParameter("owner", customerId).getResultList().stream().findFirst().orElse(0);
        if (age < policy.minimumAge() || age > policy.maximumAge() || score < policy.minimumTrustScore()
                || !accounts.hasActiveAccountInBranch(customerId, branch)) {
            throw ineligible();
        }
        long existingCards = records.createQuery("""
                select count(c) from CreditCard c where c.customerId = :owner
                and c.expiresAt > :now and c.status in (ISSUED, ACTIVE, BLOCKED)
                """, Long.class).setParameter("owner", customerId).setParameter("now", now).getSingleResult();
        if (existingCards >= policy.maximumCards()) {
            throw ineligible();
        }
        return new Eligibility(age, score);
    }

    private Results search(UUID branch, UUID customer, String status, Instant from, Instant until, Pageable page, boolean manager) {
        var now = now();
        var result = applications.list(branch, customer, from, until, status, now, page);
        return new Results(result.map(application -> details(application, now, manager)).getContent(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages());
    }

    private void audit(AuthenticatedIdentity actor, CreditCardApplication app, String action) {
        audit.recordActorEvent(actor.userId(), actor.role(), app.getBranchId(), action,
                "CREDIT_CARD_APPLICATION", app.getId().toString());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("CREDIT_CARD_APPLICATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Application not found.");
    }

    private static ApexBankException ineligible() {
        return new ApexBankException("CARD_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The customer does not meet the credit card eligibility rules.");
    }

    private static Details details(CreditCardApplication app, Instant now, boolean manager) {
        return new Details(app.getId(), app.getCustomerId(), app.getBranchId(), app.statusAt(now).name(),
                app.getValidTill(), app.getCreatedAt(), app.getReviewedAt(), app.getReviewReason(),
                app.getApprovedLimit(), app.getIssuedCardId(), manager ? app.getSubmittedTrustScore() : null);
    }

    public enum Decision { APPROVE, REJECT }

    private record Eligibility(int age, int score) {}

    public record Details(UUID applicationId, UUID customerId, UUID branchId, String status,
                          Instant validTill, Instant createdAt, Instant reviewedAt, String reviewReason,
                          BigDecimal approvedLimit, UUID cardId, Integer submittedTrustScore) {}

    public record Results(List<Details> items, int page, int pageSize, long totalElements, int totalPages) {}
}

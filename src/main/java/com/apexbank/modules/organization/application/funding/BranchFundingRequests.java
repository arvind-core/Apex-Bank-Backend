package com.apexbank.modules.organization.application.funding;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.finance.application.central.ReadBranchMovements;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Created;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Page;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Query;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Request;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess.AuthorizedAssignment;
import com.apexbank.modules.organization.domain.funding.BranchFundingRequest;
import com.apexbank.modules.organization.infrastructure.persistence.BranchFundingReadStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class BranchFundingRequests {
    static final Duration RECEIPT_RETENTION = Duration.ofDays(1);
    private static final String CREATE = "BRANCH_FUNDING_REQUEST_CREATED";
    private static final String ENTITY = "BRANCH_FUNDING_REQUEST";

    private final ManagerBranchAccess branches;
    private final CurrentIdentityService identities;
    private final DebitCardConfiguration configuration;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final BranchFundingReadStore reads;
    private final ReadBranchMovements movements;
    private final EntityManager records;
    private final Clock clock;

    @Transactional
    public Created create(AuthenticatedIdentity identity, UUID branchId, String key, BigDecimal amount, String reason) {
        AuthorizedAssignment assignment = branches.lockAuthorizedAssignment(identity, branchId);
        Money requested = positive(amount);
        String normalized = reason(reason, false);
        String digest = IdempotencyService.digestKey(key);
        var fingerprint = RequestFingerprint.builder(CREATE).uuid("branchId", branchId)
                .decimal("requestedAmount", requested.value()).text("reason", normalized == null ? "" : normalized).build();
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(identity.userId(), CREATE), key,
                fingerprint, RECEIPT_RETENTION, () -> submit(identity.userId(), branchId, assignment, digest, requested, normalized));
        return reads.find(branchId, result.resultReference(), false).orElseThrow(BranchFundingRequests::notFound)
                .originalSubmission();
    }

    private UUID submit(UUID actor, UUID branchId, AuthorizedAssignment assignment, String digest, Money amount, String reason) {
        branches.requireAvailableForNewWork(branchId);
        if (reads.usedCreateKey(assignment.managerId(), digest)) {
            throw new ApexBankException("IDEMPOTENCY_CONFLICT", HttpStatus.CONFLICT,
                    "The retained idempotency context has expired.");
        }
        if (reads.hasPending(branchId)) {
            throw new ApexBankException("BRANCH_FUNDING_PENDING", HttpStatus.CONFLICT,
                    "This branch already has a pending funding request.");
        }
        var policy = configuration.branchFunding();
        if (!policy.policy().permits(amount)) {
            throw outsideLimits();
        }
        var request = BranchFundingRequest.submit(branchId, assignment.managerId(), assignment.assignmentId(),
                digest, policy.version(), amount, reason, clock.instant().truncatedTo(ChronoUnit.MICROS));
        records.persist(request);
        audit.recordActorOutcome(actor, "MANAGER", branchId, CREATE, ENTITY, request.getId().toString(),
                null, AuditState.status("PENDING"), reason,
                AuditCommunication.fundingRequest(NotificationType.FUNDING_REQUEST_PENDING, assignment.managerId(), request.getId()));
        return request.getId();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Request managerDetail(AuthenticatedIdentity identity, UUID branchId, UUID requestId) {
        branches.requireAuthorizedBranch(identity, branchId);
        return reads.find(branchId, requestId, false).orElseThrow(BranchFundingRequests::notFound);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page managerList(AuthenticatedIdentity identity, UUID branchId, Query query) {
        branches.requireAuthorizedBranch(identity, branchId);
        return reads.list(branchId, query, false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ReadBranchMovements.Page managerMovements(AuthenticatedIdentity identity, UUID branchId,
                                                     ReadBranchMovements.Query query) {
        branches.requireAuthorizedBranch(identity, branchId);
        return movements.list(branchId, query);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Request adminDetail(AuthenticatedIdentity identity, UUID requestId) {
        identities.requireEligibleAdmin(identity);
        return reads.find(null, requestId, true).orElseThrow(BranchFundingRequests::notFound);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page adminList(AuthenticatedIdentity identity, Query query) {
        identities.requireEligibleAdmin(identity);
        return reads.list(query.branchId(), query, true);
    }

    static Money positive(BigDecimal amount) {
        if (amount != null) {
            try {
                return Money.positive(amount);
            } catch (IllegalArgumentException invalid) {
                throw validation("A positive exact INR amount is required.");
            }
        }
        throw validation("A positive exact INR amount is required.");
    }

    static String reason(String reason, boolean required) {
        if (reason == null && !required) {
            return null;
        }
        String normalized = reason == null ? "" : reason.strip();
        if (normalized.codePoints().allMatch(Character::isSpaceChar) || normalized.length() > 500
                || normalized.codePoints().anyMatch(value -> Character.isISOControl(value)
                || value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE)) {
            throw validation("Provide a nonblank reason of at most 500 characters.");
        }
        return normalized;
    }

    static ApexBankException outsideLimits() {
        return new ApexBankException("BRANCH_FUNDING_AMOUNT_OUT_OF_RANGE", HttpStatus.UNPROCESSABLE_CONTENT,
                "The amount is outside the active branch funding limits.");
    }

    static ApexBankException notFound() {
        return new ApexBankException("BRANCH_FUNDING_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND,
                "The funding request was not found.");
    }

    static ApexBankException validation(String reason) {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, reason);
    }
}

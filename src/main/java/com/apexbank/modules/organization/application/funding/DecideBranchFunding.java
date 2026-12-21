package com.apexbank.modules.organization.application.funding;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.finance.application.central.PostBranchFunding;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Request;
import com.apexbank.modules.organization.domain.funding.BranchFundingRequest;
import com.apexbank.modules.organization.domain.funding.BranchFundingRequest.Status;
import com.apexbank.modules.organization.infrastructure.persistence.BranchFundingReadStore;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DecideBranchFunding {
    private static final String OPERATION = "BRANCH_FUNDING_REQUEST_DECISION";
    private static final String ENTITY = "BRANCH_FUNDING_REQUEST";

    private final CurrentIdentityService identities;
    private final BranchLifecycleStore branches;
    private final BranchFundingReadStore reads;
    private final IdempotencyService idempotency;
    private final DebitCardConfiguration configuration;
    private final PostBranchFunding posting;
    private final AuditRecorder audit;
    private final EntityManager records;
    private final JdbcClient jdbc;
    private final Clock clock;

    @Transactional
    public DecisionResult decide(AuthenticatedIdentity identity, UUID id, String key, Decision decision,
                                 BigDecimal approvedAmount, String reason) {
        UUID actor = identities.lockEligibleAdmin(identity);
        if (decision == null || decision == Decision.REJECT && approvedAmount != null) {
            throw BranchFundingRequests.validation("Provide a decision and an amount only for approval.");
        }
        Money amount = decision == Decision.APPROVE ? BranchFundingRequests.positive(approvedAmount) : null;
        String normalized = BranchFundingRequests.reason(reason, decision == Decision.REJECT);
        var fingerprint = RequestFingerprint.builder(OPERATION).uuid("requestId", id).text("decision", decision.name())
                .text("reason", normalized == null ? "" : normalized);
        if (amount != null) {
            fingerprint.decimal("approvedAmount", amount.value());
        }
        var result = idempotency.executeWithSnapshot(IdempotencyService.Scope.authenticated(actor, OPERATION), key,
                fingerprint.build(), BranchFundingRequests.RECEIPT_RETENTION,
                () -> resolve(actor, id, IdempotencyService.digestKey(key), decision, amount, normalized));
        if ("SHORTFALL".equals(result.payload())) {
            return new DecisionResult(null, true);
        }
        return new DecisionResult(reads.find(null, id, true).orElseThrow(BranchFundingRequests::notFound), false);
    }

    private Snapshot resolve(UUID actor, UUID id, String keyDigest, Decision decision, Money amount, String reason) {
        if (jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM branch_funding_attempt WHERE admin_id = :actor AND key_digest = :key)
                """).param("actor", actor).param("key", keyDigest).query(Boolean.class).single()) {
            throw new ApexBankException("IDEMPOTENCY_CONFLICT", HttpStatus.CONFLICT,
                    "The retained idempotency context has expired.");
        }
        UUID branchId = reads.branchOf(id).orElseThrow(BranchFundingRequests::notFound);
        // The shared branch lock prevents lifecycle changes without reversing the loan and branch transfer lock order.
        var branch = branches.lockActiveBranch(branchId).orElseThrow(() ->
                new ApexBankException("BRANCH_FUNDING_BRANCH_UNAVAILABLE", HttpStatus.CONFLICT,
                        "The branch is unavailable for a funding decision."));
        var request = records.find(BranchFundingRequest.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (request.getStatus() != Status.PENDING) {
            throw new ApexBankException("BRANCH_FUNDING_REQUEST_RESOLVED", HttpStatus.CONFLICT,
                    "The funding request has already been resolved.");
        }

        if (decision == Decision.REJECT) {
            Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
            request.reject(actor, reason, now.isBefore(request.getCreatedAt()) ? request.getCreatedAt() : now);
            recordDecision(actor, branchId, branch.getCurrentManagerId(), id, "BRANCH_FUNDING_REQUEST_REJECTED",
                    AuditState.status(Status.REJECTED.name()), reason);
            return new Snapshot(id, "RESOLVED");
        }

        var policy = configuration.branchFunding();
        if (!policy.policy().permits(amount)) {
            throw BranchFundingRequests.outsideLimits();
        }
        var result = posting.post(branchId, branch.getName(), amount, request.getCreatedAt());
        jdbc.sql("""
                INSERT INTO branch_funding_attempt (financial_transaction_id, request_id, admin_id, policy_version, key_digest)
                VALUES (:event, :request, :admin, :policy, :key)
                """).param("event", result.eventId()).param("request", id).param("admin", actor)
                .param("policy", policy.version()).param("key", keyDigest).update();
        if (!result.funded()) {
            audit.recordActorEvent(actor, "ADMIN", branchId, "BRANCH_FUNDING_INSUFFICIENT_CENTRAL_FUNDS", ENTITY,
                    id.toString(), AuditState.status(Status.PENDING.name()), AuditState.status(Status.PENDING.name()),
                    "Central Ledger funds are insufficient.");
            return new Snapshot(result.eventId(), "SHORTFALL");
        }
        request.approve(actor, amount, policy.version(), reason, result.postedAt(), result.eventId());
        recordDecision(actor, branchId, branch.getCurrentManagerId(), id, "BRANCH_FUNDING_REQUEST_APPROVED",
                AuditState.branchFundingApproval(result.reference(), amount), reason);
        return new Snapshot(id, "RESOLVED");
    }

    private void recordDecision(UUID actor, UUID branch, UUID manager, UUID request, String action, AuditState outcome, String reason) {
        audit.recordActorOutcome(actor, "ADMIN", branch, action, ENTITY, request.toString(),
                AuditState.status(Status.PENDING.name()), outcome, reason,
                AuditCommunication.fundingRequest(NotificationType.FUNDING_REQUEST_RESOLVED, manager, request));
    }

    public enum Decision { APPROVE, REJECT }

    public record DecisionResult(Request request, boolean shortfall) {}
}

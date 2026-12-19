package com.apexbank.modules.organization.application.decommission;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.auth.application.identity.ManagerIdentityService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.domain.branch.Branch;
import com.apexbank.modules.organization.infrastructure.persistence.BranchDecommissionStore;
import com.apexbank.modules.organization.infrastructure.persistence.BranchLifecycleStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class BranchDecommissioning {
    static final String ENTITY = "BRANCH_DECOMMISSION";
    private static final String REQUEST = "BRANCH_DECOMMISSION_REQUESTED";

    private final CurrentIdentityService identities;
    private final ManagerIdentityService managers;
    private final BranchLifecycleStore branches;
    private final BranchDecommissionStore operations;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Accepted schedule(AuthenticatedIdentity identity, UUID source, UUID destination, String reason, String key) {
        UUID actor = identities.lockEligibleAdmin(identity);
        String normalized = normalize(reason);
        String digest = IdempotencyService.digestKey(key);
        var fingerprint = RequestFingerprint.builder(REQUEST).uuid("sourceBranchId", source)
                .uuid("destinationBranchId", destination).text("reason", normalized).build();
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor, REQUEST), key, fingerprint,
                Duration.ofDays(1), () -> submit(source, destination, actor, digest, normalized));
        var operation = operations.find(source, result.resultReference()).orElseThrow(BranchDecommissioning::notFound);
        return new Accepted(operation.id(), source, operation.destination(), operation.originalSlot(), "SCHEDULED");
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Status status(AuthenticatedIdentity identity, UUID source, UUID id) {
        identities.requireEligibleAdmin(identity);
        var operation = operations.find(source, id).orElseThrow(BranchDecommissioning::notFound);
        return new Status(operation.id(), source, operation.destination(), operation.scheduledAt(), operation.status(),
                operation.requestedAt(), operation.updatedAt(), operation.attempts(), operation.outcome(),
                operation.fundsEvent(), operation.depositsEvent());
    }

    private UUID submit(UUID source, UUID destination, UUID actor, String digest, String reason) {
        if (operations.usedKey(actor, digest)) {
            throw conflict("IDEMPOTENCY_CONFLICT", "The retained idempotency context has expired.");
        }
        if (source.equals(destination)) {
            throw new ApexBankException("BRANCH_DECOMMISSION_SAME_BRANCH", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Choose a different destination branch.");
        }

        // Lock the observed destination Manager before either branch, as in assignment replacement.
        var observed = branches.observeCurrentAssignment(destination).orElseThrow(BranchDecommissioning::notFound);
        requireActive(observed.branchStatus());
        if (observed.managerId() == null || observed.assignmentId() == null
                || managers.lockAssignmentEligibleManager(observed.managerId()).isEmpty()) {
            throw new ApexBankException("MANAGER_NOT_ELIGIBLE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The destination needs an eligible current Manager.");
        }
        var locked = branches.lockBranchesForChange(source, destination);
        if (locked.size() != 2) {
            throw notFound();
        }
        locked.forEach(branch -> requireActive(branch.getStatus()));
        if (branches.observeCurrentAssignment(destination).filter(observed::equals).isEmpty()) {
            throw conflict("BRANCH_ASSIGNMENT_CHANGED", "The destination assignment changed. Retry the request.");
        }
        if (operations.reserved(source, false) || operations.reserved(destination, false)) {
            throw conflict("BRANCH_DECOMMISSION_CONFLICT", "One of these branches already has a scheduled consolidation.");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        validatePendingWork(source, now);
        if (!operations.hasValidPositions(source) || !operations.hasValidPositions(destination)) {
            throw conflict("BRANCH_POSITIONS_UNAVAILABLE", "The branch positions do not reconcile.");
        }

        UUID operation = UUID.randomUUID();
        operations.insert(operation, source, destination, actor, digest, reason, now, DecommissionWindow.nextOpening(now));
        audit.recordActorEvent(actor, "ADMIN", source, REQUEST, ENTITY, operation.toString(), null,
                AuditState.status("SCHEDULED"), reason);
        return operation;
    }

    void validatePendingWork(UUID source, Instant now) {
        if (operations.hasPendingFunding(source)) {
            throw conflict("BRANCH_FUNDING_PENDING", "Resolve pending source funding before requesting consolidation.");
        }
        if (operations.hasUnresolvedTransfer(source, now)) {
            throw conflict("BRANCH_TRANSFER_PENDING", "Resolve open account transfers involving the source branch first.");
        }
    }

    private static String normalize(String reason) {
        String value = reason == null ? "" : reason.strip();
        if (value.length() > 500 || value.codePoints().allMatch(Character::isSpaceChar)
                || value.codePoints().anyMatch(point -> Character.isISOControl(point)
                        || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "A valid reason is required.");
        }
        return value;
    }

    private static void requireActive(Branch.Status status) {
        if (status != Branch.Status.ACTIVE) {
            throw conflict("BRANCH_NOT_ACTIVE", "Both branches must be active.");
        }
    }

    static ApexBankException conflict(String code, String detail) {
        return new ApexBankException(code, HttpStatus.CONFLICT, detail);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("BRANCH_DECOMMISSION_NOT_FOUND", HttpStatus.NOT_FOUND,
                "The branch or decommissioning operation was not found.");
    }

    public record Accepted(UUID operationId, UUID sourceBranchId, UUID destinationBranchId, Instant scheduledAt, String status) {}

    public record Status(UUID operationId, UUID sourceBranchId, UUID destinationBranchId, Instant scheduledAt, String status,
                         Instant requestedAt, Instant updatedAt, int attempts, String outcome,
                         UUID fundsReturnEventId, UUID depositRelocationEventId) {}
}

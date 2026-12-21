package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest.Status;
import com.apexbank.modules.customer.domain.profile.ProfileChanges;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.persistence.profile.ProfileChangeRequestsRepository;
import com.apexbank.modules.customer.infrastructure.persistence.profile.ProfileChangeReviewReadStore;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.notification.NotificationType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ProfileChangeReviews {
    private static final String DECIDE = "DECIDE_CUSTOMER_PROFILE_CHANGE";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final ProfileChangeReviewReadStore reads;
    private final ProfileChangeRequestsRepository requests;
    private final CustomerProfileIdentity identities;
    private final CustomerRepository customers;
    private final ProfileReviewScope scope;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final Clock clock;

    /** The organization service already authorized the branch in this read snapshot. */
    public Page list(UUID branch, Filter filter) {
        return reads.list(branch, filter, now());
    }

    /** The organization service already authorized the branch in this read snapshot. */
    public Details detail(UUID branch, UUID id) {
        var request = requests.findByIdAndBranchId(id, branch).orElseThrow(ProfileChangeReviews::notFound);
        if (request.expiredAt(now())) {
            throw notFound();
        }
        return view(request);
    }

    /** The organization service holds the current Manager, branch and assignment locks. */
    public Details decide(UUID actor, UUID manager, UUID assignment, UUID branch, UUID id, Decision decision,
                          String reason, String key) {
        String note = reason == null && decision == Decision.APPROVE ? null : CustomerProfileChanges.normalizeReason(reason);
        var route = reads.route(branch, id).orElseThrow(ProfileChangeReviews::notFound);
        if (!identities.lockEligibleReviewOwner(route.userId())) {
            throw conflict("The request owner is unavailable for review.");
        }
        var owner = customers.findByIdForUpdate(route.customerId()).filter(c -> c.getUserAccountId().equals(route.userId()))
                .orElseThrow(ProfileChangeReviews::notFound);
        if (!scope.lockEligibleAccount(owner.getId(), branch)) {
            throw conflict("The request owner has no eligible account in the selected branch.");
        }
        var request = requests.findLockedByIdAndBranchId(id, branch).filter(r -> r.getCustomerId().equals(owner.getId()))
                .orElseThrow(ProfileChangeReviews::notFound);
        var builder = RequestFingerprint.builder(DECIDE).uuid("branchId", branch).uuid("requestId", id)
                .text("decision", decision.name());
        var fingerprint = (note == null ? builder.absent("reason") : builder.text("reason", note)).build();
        idempotency.execute(Scope.authenticated(actor, DECIDE), key, fingerprint, RETENTION, () -> {
            Instant at = now();
            if (request.getStatus() != Status.PENDING || request.expiredAt(at) || at.isBefore(request.getCreatedAt())) {
                throw conflict("The request is unavailable for a decision.");
            }
            var changes = request.getProposedChanges();
            boolean approved = decision == Decision.APPROVE;
            if (approved) {
                if (!changes.currentValuesOf(owner).equals(request.getOriginalValues())) {
                    throw new ApexBankException("CONCURRENT_PROFILE_CHANGE", HttpStatus.CONFLICT,
                            "The requested profile fields changed after submission.");
                }
                owner.applyReviewedProfile(changes.fullName(),
                        changes.address() == null ? null : changes.address().toCustomerAddress(), at);
            }
            request.decide(approved, manager, assignment, note, at);
            audit.recordActorOutcome(actor, "MANAGER", branch, approved ? "CUSTOMER_PROFILE_CHANGE_APPROVED"
                            : "CUSTOMER_PROFILE_CHANGE_REJECTED", CustomerProfileChanges.ENTITY, id.toString(),
                    AuditState.status("PENDING"), AuditState.status(request.getStatus().name()), null,
                    AuditCommunication.customer(NotificationType.PROFILE_REQUEST_DECIDED, request.getCustomerId(), id));
            return id;
        });
        return view(request);
    }

    private static Details view(ProfileChangeRequest request) {
        var changes = request.getProposedChanges();
        RequestType type = changes.fullName() == null ? RequestType.ADDRESS
                : changes.address() == null ? RequestType.FULL_NAME : RequestType.FULL_NAME_AND_ADDRESS;
        return new Details(request.getId(), request.getCustomerId(), request.getBranchId(), request.getStatus(), type,
                request.getCreatedAt(), request.getValidTill(), changes, request.getReason(), request.getDecidedAt(),
                request.getDecisionReason());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException notFound() {
        return new ApexBankException("PROFILE_CHANGE_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND, "Profile change request not found.");
    }

    private static ApexBankException conflict(String detail) {
        return new ApexBankException("REQUEST_STATE_CONFLICT", HttpStatus.CONFLICT, detail);
    }

    public enum Decision { APPROVE, REJECT }
    public enum RequestType { FULL_NAME, ADDRESS, FULL_NAME_AND_ADDRESS }

    public record Filter(Status status, UUID customerId, RequestType requestType, OffsetDateTime from, OffsetDateTime until,
                         int page, int pageSize, boolean ascending) {
        public Filter {
            if (page < 0 || page > 10_000 || pageSize < 1 || pageSize > 100
                    || from != null && until != null && !from.isBefore(until)) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid profile review filters.");
            }
        }
    }

    public record Page(List<Summary> items, int page, int pageSize, long totalElements, long totalPages) {}
    public record Summary(UUID requestId, UUID customerId, Status status, RequestType requestType, Instant createdAt,
                          Instant validTill) {}

    public record Details(UUID requestId, UUID customerId, UUID branchId, Status status, RequestType requestType,
                          Instant createdAt, Instant validTill, ProfileChanges requestedChanges, String reason,
                          Instant decidedAt, String decisionReason) {
        @Override
        public String toString() {
            return "ProfileChangeReviewDetails[REDACTED]";
        }
    }
}

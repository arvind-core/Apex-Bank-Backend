package com.apexbank.modules.customer.application.profile;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest.Status;
import com.apexbank.modules.customer.domain.profile.ProfileChanges;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.persistence.profile.ProfileChangeRequestsRepository;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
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
public class CustomerProfileChanges {
    static final String ENTITY = "CUSTOMER_PROFILE_CHANGE_REQUEST";
    private static final String SUBMIT = "SUBMIT_CUSTOMER_PROFILE_CHANGE";
    private static final Duration RETENTION = Duration.ofDays(91);

    private final CustomerProfileIdentity identities;
    private final CustomerRepository customers;
    private final ProfileReviewScope reviews;
    private final DebitCardConfiguration configuration;
    private final ProfileChangeRequestsRepository requests;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional
    public Details submit(AuthenticatedIdentity actor, UUID branch, ProfileChanges proposed, String reason, String key) {
        var changes = normalize(proposed);
        String note = normalizeReason(reason);
        // Match relocation: branch, user, customer, account cohort, request.
        boolean activeBranch = reviews.lockActiveBranch(branch);
        var owner = lockCustomer(actor);
        var result = idempotency.execute(Scope.authenticated(actor.userId(), SUBMIT), key,
                fingerprint(branch, changes, note), RETENTION,
                () -> create(actor, owner, branch, activeBranch, changes, note));
        // A receipt carries only the resource ID. Deleted or expired requests stay inaccessible.
        return visible(requests.findByIdAndCustomerId(result.resultReference(), owner.getId())
                .orElseThrow(CustomerProfileChanges::notFound), now());
    }

    private UUID create(AuthenticatedIdentity actor, Customer owner, UUID branch, boolean activeBranch,
                        ProfileChanges changes, String note) {
        if (!activeBranch || !reviews.lockEligibleAccount(owner.getId(), branch)) {
            throw conflict("REQUEST_NOT_ALLOWED_IN_CURRENT_STATE", "An active owned account in the selected branch is required.");
        }
        reviews.requireAvailableForNewWork(branch);
        var original = changes.currentValuesOf(owner);
        if (changes.equals(original)) {
            throw invalid("Provide a change to the current name or address.");
        }
        var policy = configuration.profileChangeValidity();
        var pending = requests.findLockedByCustomerIdAndStatus(owner.getId(), Status.PENDING).orElse(null);
        Instant now = now();
        if (pending != null) {
            if (!pending.expiredAt(now)) {
                throw conflict("REQUEST_NOT_ALLOWED_IN_CURRENT_STATE", "A profile change request is already pending.");
            }
            requests.delete(pending);
            audit.recordSystemEvent("CUSTOMER_PROFILE_CHANGE_EXPIRED", ENTITY, pending.getId().toString());
        }
        var newRequest = requests.saveAndFlush(ProfileChangeRequest.submit(owner.getId(), branch, policy.version(),
                changes, original, note, now, now.plus(policy.policy().validity())));
        audit.recordActorEvent(actor.userId(), "CUSTOMER", branch, "CUSTOMER_PROFILE_CHANGE_SUBMITTED", ENTITY,
                newRequest.getId().toString());
        return newRequest.getId();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details read(AuthenticatedIdentity actor, UUID requestId) {
        identities.requireEligibleCustomer(actor);
        UUID owner = customers.findCustomerIdByUserAccountId(actor.userId())
                .orElseThrow(CustomerProfileChanges::authenticationFailed);
        return visible(requests.findByIdAndCustomerId(requestId, owner).orElseThrow(CustomerProfileChanges::notFound), now());
    }

    @Transactional
    public void cancel(AuthenticatedIdentity actor, UUID requestId) {
        var owner = lockCustomer(actor);
        var request = requests.findLockedByIdAndCustomerId(requestId, owner.getId())
                .orElseThrow(CustomerProfileChanges::notFound);
        if (request.getStatus() != Status.PENDING || request.expiredAt(now())) {
            throw conflict("PROFILE_CHANGE_REQUEST_NOT_CANCELLABLE", "The profile change request cannot be cancelled.");
        }
        requests.delete(request);
        audit.recordActorEvent(actor.userId(), "CUSTOMER", request.getBranchId(), "CUSTOMER_PROFILE_CHANGE_CANCELLED",
                ENTITY, request.getId().toString());
    }

    private Customer lockCustomer(AuthenticatedIdentity actor) {
        identities.lockEligibleCustomer(actor);
        return customers.findByUserAccountIdForUpdate(actor.userId()).orElseThrow(CustomerProfileChanges::authenticationFailed);
    }

    private static Details visible(ProfileChangeRequest request, Instant now) {
        if (request.expiredAt(now)) {
            throw notFound();
        }
        return new Details(request.getId(), request.getStatus(), request.getBranchId(),
                request.getCreatedAt(), request.getValidTill(), request.getProposedChanges(), request.getReason(),
                request.getDecidedAt(), request.getStatus() == Status.REJECTED ? request.getDecisionReason() : null);
    }

    private static ProfileChanges normalize(ProfileChanges proposed) {
        try {
            return proposed.normalized();
        } catch (IllegalArgumentException invalid) {
            throw invalid("Provide a valid name or complete address.");
        }
    }

    static String normalizeReason(String reason) {
        try {
            if (reason == null || reason.codePoints().anyMatch(Character::isISOControl)) {
                throw invalid("Provide a valid reason.");
            }
            String note = ProfileChanges.checkedText(reason.strip());
            if (note.length() > 500) {
                throw invalid("Provide a valid reason.");
            }
            return note;
        } catch (IllegalArgumentException invalid) {
            throw invalid("Provide a valid reason.");
        }
    }

    private static RequestFingerprint fingerprint(UUID branch, ProfileChanges changes, String reason) {
        var fingerprint = RequestFingerprint.builder(SUBMIT).uuid("branchId", branch).text("reason", reason);
        if (changes.fullName() != null) {
            fingerprint.text("fullName", changes.fullName());
        }
        var address = changes.address();
        if (address != null) {
            fingerprint.text("line1", address.line1()).text("city", address.city()).text("state", address.state())
                    .text("postalCode", address.postalCode()).text("country", address.country());
            if (address.line2() != null) {
                fingerprint.text("line2", address.line2());
            }
        }
        return fingerprint.build();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static ApexBankException authenticationFailed() {
        return new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED, "Authentication failed.");
    }

    private static ApexBankException notFound() {
        return new ApexBankException("PROFILE_CHANGE_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND, "Profile change request not found.");
    }

    private static ApexBankException invalid(String message) {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, message);
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public record Details(UUID requestId, Status status, UUID branchId, Instant createdAt, Instant validTill,
                          ProfileChanges requestedChanges, String reason, Instant decidedAt, String decisionReason) {
        @Override
        public String toString() {
            return "ProfileChangeDetails[REDACTED]";
        }
    }
}

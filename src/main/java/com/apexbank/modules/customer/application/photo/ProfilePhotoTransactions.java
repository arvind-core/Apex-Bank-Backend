package com.apexbank.modules.customer.application.photo;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerRepository;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore;
import com.apexbank.modules.customer.infrastructure.photo.ProfilePhotoStore.State;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class ProfilePhotoTransactions {
    private static final Duration RETENTION = Duration.ofHours(24);
    private static final RequestFingerprint REMOVE = RequestFingerprint.builder("PROFILE_PHOTO_REMOVE").build();

    private final CustomerProfileIdentity identities;
    private final CustomerRepository customers;
    private final ProfilePhotoStore photos;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final Clock clock;

    @Transactional(readOnly = true)
    public State snapshot(AuthenticatedIdentity actor) {
        identities.requireEligibleCustomer(actor);
        return photos.findByOwner(actor.userId()).orElseThrow(ProfilePhotoTransactions::ineligible);
    }

    @Transactional
    public Optional<ProfilePhotoLifecycle.Result> reserve(Write write, String photoDigest, Optional<String> destination) {
        State current = lock(write.actor());
        var replay = replay(write, current);
        if (replay.isPresent()) {
            return replay;
        }
        requireUnchanged(write, current);
        if (write.create() && current.hasKey()) {
            throw conflict();
        }
        if (!write.create() && current.photo() == null) {
            throw new ApexBankException("PROFILE_PHOTO_NOT_FOUND", HttpStatus.NOT_FOUND, "Profile photo is unavailable.");
        }
        if (!photos.reserve(write.candidate(), photoDigest, destination.orElseThrow(ProfilePhotoLifecycle::unavailable))) {
            throw ProfilePhotoLifecycle.unavailable();
        }
        return Optional.empty();
    }

    @Transactional
    public ProfilePhotoLifecycle.Result complete(Write write, int size) {
        State current = lock(write.actor());
        var receipt = replay(write, current);
        if (receipt.isPresent()) {
            photos.retireCandidate(write.candidate());
            return receipt.get();
        }
        requireUnchanged(write, current);
        Snapshot result = idempotency.executeWithSnapshot(write.scope(), write.key(), write.fingerprint(), RETENTION, () -> {
            if (!photos.activate(write.candidate())) {
                throw conflict();
            }
            Instant updated = clock.instant().truncatedTo(ChronoUnit.MICROS);
            photos.setPhoto(current.customer(), write.candidate(), size, updated);
            retirePhoto(current);
            audit(write.actor(), current, write.create() ? "CUSTOMER_PROFILE_PHOTO_CREATED" : "CUSTOMER_PROFILE_PHOTO_REPLACED");
            return new Snapshot(write.candidate(), updated.toString());
        });
        return result(result, write.candidate());
    }

    @Transactional
    public Optional<ProfilePhotoLifecycle.Result> confirm(Write write) {
        return replay(write, lock(write.actor()));
    }

    @Transactional
    public void remove(AuthenticatedIdentity actor, String key, UUID decision) {
        State current = lock(actor);
        if (key == null) {
            clear(actor, current, decision);
        } else {
            idempotency.executeWithSnapshot(removeScope(actor), key, REMOVE, RETENTION, () -> {
                clear(actor, current, decision);
                return new Snapshot(decision, "removed");
            });
        }
    }

    @Transactional
    public boolean confirmRemoval(AuthenticatedIdentity actor, String key, UUID decision) {
        State current = lock(actor);
        return key == null ? decision.equals(current.generation())
                : idempotency.replaySnapshot(removeScope(actor), key, REMOVE).isPresent();
    }

    private static Scope removeScope(AuthenticatedIdentity actor) {
        return Scope.authenticated(actor.userId(), "PROFILE_PHOTO_REMOVE");
    }

    private void clear(AuthenticatedIdentity actor, State current, UUID decision) {
        // Even an empty DELETE invalidates a create which observed the previous generation.
        photos.clearPhoto(current.customer(), decision);
        retirePhoto(current);
        if (current.hasKey()) {
            audit(actor, current, "CUSTOMER_PROFILE_PHOTO_REMOVED");
        }
    }

    private void retirePhoto(State current) {
        if (current.photo() != null) {
            photos.retireActive(current.photo().revision());
        }
    }

    private void audit(AuthenticatedIdentity actor, State current, String action) {
        audit.recordActorOutcome(actor.userId(), actor.role(), null, action, "CUSTOMER", current.customer().toString(),
                AuditCommunication.user(NotificationType.PROFILE_CHANGED, actor.userId(), current.customer()));
    }

    private Optional<ProfilePhotoLifecycle.Result> replay(Write write, State current) {
        UUID active = current.photo() == null ? null : current.photo().revision();
        return idempotency.replaySnapshot(write.scope(), write.key(), write.fingerprint())
                .map(receipt -> result(receipt, active));
    }

    private static ProfilePhotoLifecycle.Result result(Snapshot receipt, UUID active) {
        return new ProfilePhotoLifecycle.Result(receipt.reference(), Instant.parse(receipt.payload()),
                receipt.reference().equals(active));
    }

    private State lock(AuthenticatedIdentity actor) {
        identities.lockEligibleCustomer(actor);
        UUID customer = customers.findByUserAccountIdForUpdate(actor.userId())
                .orElseThrow(ProfilePhotoTransactions::ineligible).getId();
        return photos.findByCustomer(customer).orElseThrow(ProfilePhotoTransactions::ineligible);
    }

    private static void requireUnchanged(Write write, State current) {
        if (!write.expected().customer().equals(current.customer())
                || !Objects.equals(write.expected().generation(), current.generation())
                || write.expected().hasKey() != current.hasKey()) {
            throw conflict();
        }
    }

    private static ApexBankException conflict() {
        return new ApexBankException("PROFILE_PHOTO_CONFLICT", HttpStatus.CONFLICT, "The profile photo state has changed.");
    }

    private static ApexBankException ineligible() {
        return new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED, "Authentication failed.");
    }

    record Write(AuthenticatedIdentity actor, String key, RequestFingerprint fingerprint, boolean create,
                 UUID candidate, State expected) {
        Scope scope() {
            return Scope.authenticated(actor.userId(), create ? "PROFILE_PHOTO_CREATE" : "PROFILE_PHOTO_REPLACE");
        }

        @Override
        public String toString() {
            return "ProfilePhotoWrite[REDACTED]";
        }
    }
}

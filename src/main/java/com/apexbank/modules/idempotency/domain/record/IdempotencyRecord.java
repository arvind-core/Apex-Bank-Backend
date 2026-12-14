package com.apexbank.modules.idempotency.domain.record;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "idempotency_record")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class IdempotencyRecord {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_account_id", updatable = false)
    private UUID userAccountId;

    @Column(
            name = "registration_challenge_reference",
            updatable = false
    )
    private UUID registrationChallengeReference;

    @Column(
            name = "operation_type",
            nullable = false,
            length = 64,
            updatable = false
    )
    private String operationType;

    @Column(
            name = "idempotency_key_digest",
            nullable = false,
            length = 64,
            updatable = false
    )
    private String idempotencyKeyDigest;

    @Column(
            name = "request_fingerprint",
            nullable = false,
            length = 64,
            updatable = false
    )
    private String requestFingerprint;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private Status status;

    @Column(name = "result_reference")
    private UUID resultReference;

    @Column(name = "result_snapshot", columnDefinition = "text")
    private String resultSnapshot;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    public enum Status {
        PROCESSING,
        COMPLETED
    }

    public boolean isCompleted() {
        return status == Status.COMPLETED;
    }

    public boolean isExpiredAt(Instant now) {

        Objects.requireNonNull(now, "Timestamp is required");

        return !now.isBefore(expiresAt);
    }

    public void complete(
            UUID resultReference,
            Instant now,
            Instant retentionDeadline
    ) {
        complete(resultReference, now, retentionDeadline, null);
    }

    public void complete(UUID resultReference, Instant now, Instant retentionDeadline, String resultSnapshot) {
        if (status != Status.PROCESSING) {
            throw new IllegalStateException(
                    "Only a processing idempotency record "
                            + "can be completed"
            );
        }

        Objects.requireNonNull(
                resultReference,
                "Result reference is required"
        );

        Objects.requireNonNull(
                now,
                "Completion timestamp is required"
        );

        Objects.requireNonNull(
                retentionDeadline,
                "Retention deadline is required"
        );

        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "Completion timestamp cannot move backwards"
            );
        }

        if (!retentionDeadline.isAfter(now)) {
            throw new IllegalArgumentException(
                    "Retention deadline must be after completion"
            );
        }

        this.resultReference = resultReference;
        this.resultSnapshot = resultSnapshot;
        this.status = Status.COMPLETED;
        this.updatedAt = now;
        this.expiresAt = retentionDeadline;
    }

    @Override
    public boolean equals(Object other) {

        if (this == other) {
            return true;
        }

        if (!(other instanceof IdempotencyRecord record)) {
            return false;
        }

        UUID currentId = getId();

        return currentId != null
                && currentId.equals(record.getId());
    }

    @Override
    public int hashCode() {
        return IdempotencyRecord.class.hashCode();
    }
}
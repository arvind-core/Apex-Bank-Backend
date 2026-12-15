package com.apexbank.modules.idempotency.application.execution;

import org.springframework.transaction.support.TransactionSynchronization;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.idempotency.domain.record.IdempotencyRecord;
import com.apexbank.modules.idempotency.infrastructure.persistence.IdempotencyRecordRepository;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
@Slf4j
public class IdempotencyService {

    private static final String REGISTRATION_OPERATION =
            "REGISTRATION_COMPLETION";

    private static final Pattern OPERATION_PATTERN =
            Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

    private static final Pattern KEY_PATTERN =
            Pattern.compile("[A-Za-z0-9._~-]{1,128}");

    private static final Duration MINIMUM_RETENTION =
            Duration.of(1, ChronoUnit.MICROS);

    private final IdempotencyRecordRepository repository;

    private final EntityManager entityManager;

    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public Result execute(
            Scope scope,
            String idempotencyKey,
            RequestFingerprint fingerprint,
            Duration retention,
            Supplier<UUID> businessAction
    ) {
        Objects.requireNonNull(businessAction, "Business action is required");
        var result = executeRetained(scope, idempotencyKey, fingerprint, retention,
                () -> new Snapshot(businessAction.get(), null));
        return new Result(result.snapshot().reference(), result.replayed());
    }

    /** Retains a bounded logical response for operations whose result row is temporary. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Snapshot executeWithSnapshot(Scope scope, String idempotencyKey, RequestFingerprint fingerprint,
                                        Duration retention, Supplier<Snapshot> businessAction) {
        return executeWithSnapshotResult(scope, idempotencyKey, fingerprint, retention, businessAction).snapshot();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public RetainedResult executeWithSnapshotResult(Scope scope, String idempotencyKey, RequestFingerprint fingerprint,
                                                    Duration retention, Supplier<Snapshot> businessAction) {
        var result = executeRetained(scope, idempotencyKey, fingerprint, retention, businessAction);
        Objects.requireNonNull(result.snapshot().payload(), "Retained response snapshot is missing");
        return result;
    }

    private RetainedResult executeRetained(Scope scope, String idempotencyKey, RequestFingerprint fingerprint,
                                           Duration retention, Supplier<Snapshot> businessAction) {
        requireWritableTransaction();

        Objects.requireNonNull(scope, "Scope is required");

        Objects.requireNonNull(
                fingerprint,
                "Request fingerprint is required"
        );

        Objects.requireNonNull(
                businessAction,
                "Business action is required"
        );

        validateRetention(retention);

        String keyDigest = digestKey(idempotencyKey);

        UUID recordId = UUID.randomUUID();

        Instant createdAt = now();

        int inserted = repository.insertProcessingRecord(
                recordId,
                scope.userAccountId(),
                scope.registrationChallengeReference(),
                scope.operationType(),
                keyDigest,
                fingerprint.digest(),
                createdAt,
                retentionDeadline(createdAt, retention)
        );

        if (inserted == 0) {

            return replay(
                    scope,
                    keyDigest,
                    fingerprint
            );
        }

        if (inserted != 1) {
            throw new IllegalStateException(
                    "Unexpected idempotency insertion result"
            );
        }

        IdempotencyRecord record = repository
                .findById(recordId)
                .orElseThrow(() ->
                        new IllegalStateException(
                                "Claimed idempotency record is missing"
                        )
                );

        Snapshot result = Objects.requireNonNull(businessAction.get(), "Business action must return a result");

        Instant completedAt = now();

        record.complete(
                result.reference(),
                completedAt,
                retentionDeadline(completedAt, retention),
                result.payload()
        );

        repository.saveAndFlush(record);

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "IDEMPOTENCY_COMPLETED")
                            .addKeyValue("operation", "IDEMPOTENCY_EXECUTION")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("Idempotency result committed");
                }
            });
        }

        return new RetainedResult(result, false);
    }

    /**
     * Replays an existing registration result without
     * acquiring a new processing claim.
     *
     * Intended for registration completion when current
     * retention configuration is unavailable.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Result> replayRegistration(
            UUID registrationChallengeReference,
            String idempotencyKey,
            RequestFingerprint fingerprint
    ) {

        requireWritableTransaction();

        Objects.requireNonNull(
                fingerprint,
                "Request fingerprint is required"
        );

        Scope scope = Scope.registration(
                registrationChallengeReference
        );

        String keyDigest = digestKey(idempotencyKey);

        return findReplay(
                scope,
                keyDigest,
                fingerprint
        ).map(result -> new Result(result.snapshot().reference(), result.replayed()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Result> replayAuthenticated(UUID userId, String operation, String key, RequestFingerprint fingerprint) {
        requireWritableTransaction();
        var scope = Scope.authenticated(userId, operation);
        return findReplay(scope, digestKey(key), Objects.requireNonNull(fingerprint, "Request fingerprint is required"))
                .map(result -> new Result(result.snapshot().reference(), result.replayed()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Snapshot> replaySnapshot(Scope scope, String key, RequestFingerprint fingerprint) {
        requireWritableTransaction();
        return findReplay(scope, digestKey(key), fingerprint).map(RetainedResult::snapshot);
    }

    private RetainedResult replay(
            Scope scope,
            String keyDigest,
            RequestFingerprint fingerprint
    ) {

        return findReplay(
                scope,
                keyDigest,
                fingerprint
        ).orElseThrow(() ->
                conflict("The retained idempotency context is no longer available.")
        );
    }

    private Optional<RetainedResult> findReplay(
            Scope scope,
            String keyDigest,
            RequestFingerprint fingerprint
    ) {

        return repository
                .findScopedRecordForUpdate(
                        scope.userAccountId(),
                        scope.registrationChallengeReference(),
                        scope.operationType(),
                        keyDigest
                )
                .map(record ->
                        validateReplay(record, fingerprint)
                );
    }

    private RetainedResult validateReplay(
            IdempotencyRecord record,
            RequestFingerprint fingerprint
    ) {

        // Ensure that a caller-owned persistence context
        // cannot supply a stale managed representation.
        entityManager.refresh(
                record,
                LockModeType.PESSIMISTIC_WRITE
        );

        if (!record.getRequestFingerprint()
                .equals(fingerprint.digest())) {

            throw conflict(
                    "The idempotency key is already associated "
                            + "with a different request."
            );
        }

        if (!record.isCompleted()) {

            // A separately committed PROCESSING record is not
            // part of the supported synchronous lifecycle.
            // This also rejects recursive execution of the
            // same idempotency context.
            throw new IllegalStateException(
                    "Idempotency record has no completed result"
            );
        }

        // Evaluate retention after acquiring the database lock.
        if (record.isExpiredAt(now())) {

            throw conflict(
                    "The retained idempotency context has expired."
            );
        }

        UUID resultReference = Objects.requireNonNull(
                record.getResultReference(),
                "Completed idempotency result is missing"
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "IDEMPOTENCY_REPLAYED")
                            .addKeyValue("operation", "IDEMPOTENCY_EXECUTION")
                            .addKeyValue("outcome", "REPLAYED")
                            .log("Committed idempotency result replayed");
                }
            });
        }

        return new RetainedResult(new Snapshot(resultReference, record.getResultSnapshot()), true);
    }

    private Instant now() {

        return clock.instant()
                .truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant retentionDeadline(
            Instant from,
            Duration retention
    ) {

        return from.plus(retention)
                .truncatedTo(ChronoUnit.MICROS);
    }

    private static void validateRetention(Duration retention) {

        if (retention == null
                || retention.compareTo(MINIMUM_RETENTION) < 0) {

            throw new IllegalArgumentException(
                    "A positive idempotency retention "
                            + "duration is required"
            );
        }
    }

    public static String digestKey(String key) {

        if (key == null
                || !KEY_PATTERN.matcher(key).matches()) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid Idempotency-Key is required."
            );
        }

        try {

            byte[] digest = MessageDigest
                    .getInstance("SHA-256")
                    .digest(
                            key.getBytes(StandardCharsets.US_ASCII)
                    );

            return HexFormat.of().formatHex(digest);

        } catch (NoSuchAlgorithmException exception) {

            throw new IllegalStateException(
                    "SHA-256 is unavailable",
                    exception
            );
        }
    }

    private static ApexBankException conflict(String message) {
        log.atWarn()
                .addKeyValue("event", "IDEMPOTENCY_CONFLICT")
                .addKeyValue("operation", "IDEMPOTENCY_EXECUTION")
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue("errorCode", "IDEMPOTENCY_CONFLICT")
                .log("Idempotency request rejected");

        return new ApexBankException(
                "IDEMPOTENCY_CONFLICT",
                HttpStatus.CONFLICT,
                message
        );
    }

    private static void requireWritableTransaction() {

        if (!TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()) {

            throw new IllegalTransactionStateException(
                    "Idempotency execution requires "
                            + "an existing writable transaction"
            );
        }
    }

    public record Scope(
            UUID userAccountId,
            UUID registrationChallengeReference,
            String operationType
    ) {

        public Scope {

            if (operationType == null
                    || !OPERATION_PATTERN
                            .matcher(operationType)
                            .matches()) {

                throw new IllegalArgumentException(
                        "Invalid idempotency operation type"
                );
            }

            boolean authenticated = userAccountId != null;

            boolean registration =
                    registrationChallengeReference != null;

            if (authenticated == registration) {

                throw new IllegalArgumentException(
                        "Exactly one idempotency owner "
                                + "must be supplied"
                );
            }

            if (registration
                    != REGISTRATION_OPERATION.equals(operationType)) {

                throw new IllegalArgumentException(
                        "Idempotency operation does not "
                                + "match its ownership scope"
                );
            }
        }

        public static Scope authenticated(
                UUID trustedUserAccountId,
                String operationType
        ) {

            return new Scope(
                    Objects.requireNonNull(
                            trustedUserAccountId,
                            "Authenticated user is required"
                    ),
                    null,
                    operationType
            );
        }

        public static Scope registration(
                UUID registrationChallengeReference
        ) {

            return new Scope(
                    null,
                    Objects.requireNonNull(
                            registrationChallengeReference,
                            "Registration reference is required"
                    ),
                    REGISTRATION_OPERATION
            );
        }
    }

    public record Snapshot(UUID reference, String payload) {
        public Snapshot {
            Objects.requireNonNull(reference, "Result reference is required");
        }

        @Override
        public String toString() {
            return "Snapshot[REDACTED]";
        }
    }

    public record RetainedResult(Snapshot snapshot, boolean replayed) {}

    public record Result(
            UUID resultReference,
            boolean replayed
    ) {
    }
}

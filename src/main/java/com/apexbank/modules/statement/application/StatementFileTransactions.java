package com.apexbank.modules.statement.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.statement.domain.StatementObject;
import com.apexbank.modules.statement.domain.StatementRequest.Metadata;
import com.apexbank.modules.statement.domain.StatementRequest.Status;
import com.apexbank.modules.statement.infrastructure.StatementRequestStore;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.ReadyCache;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class StatementFileTransactions {
    private final AccountAccess access;
    private final StatementRequestStore requests;
    private final StatementWorkStore work;
    private final IdempotencyService idempotency;
    private final Clock clock;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public ReadyCache authorizeFile(AuthenticatedIdentity actor, UUID id) {
        UUID customer = access.requireReadableCustomer(actor);
        Instant now = now();
        return artifact(customer, metadata(customer, id, now), now);
    }

    @Transactional(timeout = 5)
    public Optional<UUID> replayResend(AuthenticatedIdentity actor, UUID id, String key) {
        UUID customer = access.lockCustomer(actor);
        metadata(customer, id, now());
        return idempotency.replaySnapshot(scope(actor), key, fingerprint(id)).map(Snapshot::reference);
    }

    @Transactional(timeout = 5)
    public UUID acceptResend(AuthenticatedIdentity actor, UUID request, String key, StatementObject checked) {
        UUID customer = access.lockCustomer(actor);
        Instant now = now();
        var metadata = metadata(customer, request, now);
        if (key == null) {
            return enqueue(customer, metadata, checked, now);
        }
        return idempotency.executeWithSnapshot(scope(actor), key, fingerprint(request), Duration.ofHours(24), () -> {
            UUID delivery = enqueue(customer, metadata, checked, now);
            return new Snapshot(delivery, delivery.toString());
        }).reference();
    }

    private UUID enqueue(UUID customer, Metadata metadata, StatementObject checked, Instant now) {
        var current = artifact(customer, metadata, now).object();
        if (!current.equals(checked)) {
            throw Statements.fileExpired();
        }
        return work.enqueueResend(customer, metadata.statementRequestId(), current.id(), UUID.randomUUID(), now);
    }

    private Metadata metadata(UUID customer, UUID id, Instant now) {
        return requests.find(customer, id, now).orElseThrow(Statements::notFound);
    }

    private ReadyCache artifact(UUID customer, Metadata metadata, Instant now) {
        if (metadata.status() != Status.READY) {
            throw new ApexBankException("STATEMENT_NOT_READY", HttpStatus.CONFLICT, "The statement file is not ready.");
        }
        if (!now.isBefore(metadata.expiresAt())) {
            throw Statements.fileExpired();
        }
        return new ReadyCache(customer, work.availableArtifact(customer, metadata.statementRequestId(), now)
                .orElseThrow(Statements::fileExpired), metadata.expiresAt());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static Scope scope(AuthenticatedIdentity actor) {
        return Scope.authenticated(actor.userId(), "STATEMENT_RESEND");
    }

    private static RequestFingerprint fingerprint(UUID id) {
        return RequestFingerprint.builder("statement.resend").uuid("request", id).build();
    }
}

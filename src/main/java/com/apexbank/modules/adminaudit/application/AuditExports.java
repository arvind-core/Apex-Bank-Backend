package com.apexbank.modules.adminaudit.application;

import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditEntries;
import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditExportStore;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AuditExports {
    private static final String ENTITY = "AUDIT_EXPORT";
    private static final String REQUEST = "AUDIT_EXPORT_REQUESTED";
    private static final Duration MAX_RANGE = Duration.ofDays(31);
    private static final Duration ACCESS_WINDOW = Duration.ofMinutes(15);
    private static final Duration REPLAY_WINDOW = Duration.ofDays(1);

    private final CurrentIdentityService identities;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final AuditEntries entries;
    private final AuditExportStore store;
    private final Clock clock;

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Accepted request(AuthenticatedIdentity identity, AuditFilters filters, String key) {
        UUID requester = identities.lockEligibleAdmin(identity);
        if (filters.from() == null || filters.to() == null) {
            throw AuditFilters.invalid();
        }
        if (Duration.between(filters.from(), filters.to()).compareTo(MAX_RANGE) > 0) {
            throw new ApexBankException("AUDIT_EXPORT_RANGE_TOO_WIDE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Choose a date range of at most 31 days.");
        }
        UUID id = idempotency.execute(IdempotencyService.Scope.authenticated(requester, REQUEST), key,
                fingerprint(filters), REPLAY_WINDOW, () -> accept(requester, filters)).resultReference();
        return new Accepted(id, statusOf(requester, id).status());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Status status(AuthenticatedIdentity identity, UUID id) {
        identities.requireEligibleAdmin(identity);
        return statusOf(identity.userId(), id);
    }

    @Transactional
    public Download authorizeDownload(AuthenticatedIdentity identity, UUID id) {
        UUID requester = identities.lockEligibleAdmin(identity);
        var job = store.find(requester, id, true).orElseThrow(() -> inaccessible(requester, id));
        requireUnexpired(job.expiresAt());
        if (!"READY".equals(job.status())) {
            throw new ApexBankException("AUDIT_EXPORT_NOT_READY", HttpStatus.CONFLICT,
                    "This audit export is not ready. Check the export status.");
        }
        var events = entries.selectedEvents(id);
        if (events.size() != job.rowCount()) {
            throw new IllegalStateException("The sealed audit export selection is incomplete");
        }
        if (!AuditCsv.fits(events)) {
            throw new ApexBankException("AUDIT_EXPORT_CSV_LIMIT", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Choose a narrower audit export.");
        }
        requireUnexpired(job.expiresAt());
        audit.recordActorEvent(requester, "ADMIN", null, "AUDIT_EXPORT_DOWNLOAD_AUTHORIZED", ENTITY, id.toString());
        return new Download(events);
    }

    private UUID accept(UUID requester, AuditFilters filters) {
        var selected = entries.selectIds(filters, AuditCsv.MAX_ROWS + 1);
        if (selected.size() > AuditCsv.MAX_ROWS) {
            throw new ApexBankException("AUDIT_EXPORT_ROW_LIMIT", HttpStatus.UNPROCESSABLE_CONTENT,
                    "This export exceeds 5,000 records. Narrow the date range or add filters.");
        }
        UUID id = UUID.randomUUID();
        Instant expiresAt = clock.instant().truncatedTo(ChronoUnit.MICROS).plus(ACCESS_WINDOW);
        store.insert(id, requester, expiresAt, selected);
        audit.recordActorEvent(requester, "ADMIN", null, REQUEST, ENTITY, id.toString());
        return id;
    }

    private Status statusOf(UUID requester, UUID id) {
        var job = store.find(requester, id, false).orElse(null);
        if (job == null) {
            if (!entries.hasExportReceipt(requester, id)) {
                throw notFound();
            }
            return new Status(id, State.EXPIRED, null, null);
        }
        if (!clock.instant().isBefore(job.expiresAt())) {
            return new Status(id, State.EXPIRED, job.expiresAt(), null);
        }
        return new Status(id, State.valueOf(job.status()), job.expiresAt(), job.failureCode());
    }

    private ApexBankException inaccessible(UUID requester, UUID id) {
        return entries.hasExportReceipt(requester, id) ? expired() : notFound();
    }

    private void requireUnexpired(Instant expiresAt) {
        if (!clock.instant().isBefore(expiresAt)) {
            throw expired();
        }
    }

    private static ApexBankException notFound() {
        return new ApexBankException("AUDIT_EXPORT_NOT_FOUND", HttpStatus.NOT_FOUND, "Audit export not found.");
    }

    private static ApexBankException expired() {
        return new ApexBankException("AUDIT_EXPORT_EXPIRED", HttpStatus.GONE, "This audit export has expired.");
    }

    private static RequestFingerprint fingerprint(AuditFilters filters) {
        return RequestFingerprint.builder(REQUEST)
                .text("format", "CSV")
                .text("actorId", Objects.toString(filters.actorId(), ""))
                .text("role", Objects.toString(filters.role(), ""))
                .text("branchId", Objects.toString(filters.branchId(), ""))
                .text("entityType", Objects.toString(filters.entityType(), ""))
                .text("entityId", Objects.toString(filters.entityId(), ""))
                .text("action", Objects.toString(filters.action(), ""))
                .text("from", filters.from().toString())
                .text("to", filters.to().toString())
                .text("sort", filters.sort().name()).build();
    }

    public enum State { PENDING, READY, FAILED, EXPIRED }

    public record Accepted(UUID exportId, State status) {}

    public record Status(UUID exportId, State status, Instant expiresAt, String failureCode) {}

    public static final class Download {
        private final List<AuditEvent> events;

        private Download(List<AuditEvent> events) {
            this.events = List.copyOf(events);
        }

        public void writeTo(OutputStream output) throws IOException {
            AuditCsv.write(events, output);
        }
    }
}

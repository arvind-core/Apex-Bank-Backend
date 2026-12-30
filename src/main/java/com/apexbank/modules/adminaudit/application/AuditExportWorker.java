package com.apexbank.modules.adminaudit.application;

import java.util.function.BooleanSupplier;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import org.springframework.context.event.EventListener;
import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditEntries;
import com.apexbank.modules.adminaudit.infrastructure.persistence.AuditExportStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class AuditExportWorker {
    private static final int CLAIM_BATCH = 4;
    private static final Duration LEASE = Duration.ofSeconds(30);

    private final AuditExportStore store;
    private final AuditEntries entries;
    private final Clock clock;

    public void runBatch() {
        runBatch(() -> true);
    }

    private void runBatch(BooleanSupplier canStart) {
        Instant cutoff = now();
        store.deleteExpired(cutoff);
        store.reapExhausted(cutoff);

        for (int index = 0; index < CLAIM_BATCH && canStart.getAsBoolean(); index++) {
            Instant started = now();
            var lease = store.claim(started, started.plus(LEASE)).orElse(null);
            if (lease == null) {
                return;
            }
            // The claim is already committed. Interruption leaves the lease recoverable.
            var events = entries.selectedEvents(lease.id());
            if (events.size() != lease.rowCount()) {
                throw new IllegalStateException("The sealed audit export selection is incomplete");
            }
            String failure = AuditCsv.fits(events) ? null : "CSV_LIMIT_EXCEEDED";
            store.finish(lease, now(), failure);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.AUDIT_EXPORT || !event.canStart()) {
            return;
        }
        runBatch(event::canStart);
    }
}

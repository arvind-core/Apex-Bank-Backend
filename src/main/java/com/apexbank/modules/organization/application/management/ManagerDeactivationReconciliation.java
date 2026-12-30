package com.apexbank.modules.organization.application.management;

import com.apexbank.shared.scheduling.MaintenanceRequested;
import org.springframework.context.event.EventListener;
import com.apexbank.modules.auth.application.identity.DueManagerDeactivations;
import com.apexbank.modules.auth.application.identity.DueManagerDeactivations.Candidate;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class ManagerDeactivationReconciliation {
    private static final int BATCH_SIZE = 25;
    private static final long START_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(9);
    private final DueManagerDeactivations schedules;
    private final ProcessManagerDeactivation processor;

    // Progress through due rows even when processing fails. Every wrap or restart can retry retained rows.
    private Candidate cursor;

    public void runDueBatch() {
        reconcileBatch();
    }

    private synchronized void reconcileBatch() {
        long started = System.nanoTime();
        var candidates = schedules.findDue(cursor, BATCH_SIZE);
        if (candidates.isEmpty() && cursor != null) {
            cursor = null;
            candidates = schedules.findDue(null, BATCH_SIZE);
        }
        int applied = 0;
        int skipped = 0;
        int failed = 0;
        for (var candidate : candidates) {
            // Reserve the rest of the 12-second budget for the final transaction.
            if (System.nanoTime() - started >= START_WINDOW_NANOS) {
                break;
            }
            cursor = candidate;
            try {
                if (processor.process(candidate.employeeId(), candidate.scheduleId(), candidate.deadline())) {
                    applied++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException failure) {
                failed++;
            }
        }
        if (failed > 0) {
            log.warn("Manager deactivation reconciliation: applied={}, skipped={}, failed={}. Failed work remains eligible.",
                    applied, skipped, failed);
        }
    }

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.MANAGER_DEACTIVATION || !event.canStart()) {
            return;
        }
        reconcileBatch();
    }
}

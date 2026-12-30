package com.apexbank.modules.account.application.scheduled;

import com.apexbank.shared.scheduling.Production;
import org.springframework.context.annotation.Conditional;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentReadStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState;
import java.util.List;
import java.util.UUID;
import java.util.function.IntSupplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
@RequiredArgsConstructor
@Conditional(Production.SchedulerCondition.class)
@ConditionalOnProperty(prefix = "apexbank.scheduling.aws", name = "enabled", havingValue = "true")
public class ScheduledPaymentRecovery {

    private static final int BATCH_SIZE = 10;
    private static final int MIN_REMAINING_MILLIS = 75_000;

    private final ScheduledPaymentReadStore reads;
    private final ExecuteScheduledPayment execution;
    private final ScheduledPaymentSyncWorker synchronization;
    private final ScheduledPaymentSyncStore syncStore;

    public void recover(IntSupplier remainingMillis) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Recovery must run outside a transaction");
        }
        var pass = new Pass(remainingMillis);
        runPass(pass);
        if (pass.failures > 0) {
            // Each step owns its transaction. A Lambda retry may safely resume after partial progress.
            throw new IllegalStateException("Scheduled payment recovery incomplete (" + pass.failures + " failed steps)");
        }
    }

    private void runPass(Pass pass) {
        if (!pass.hasTime()) {
            return;
        }
        var due = readSafely(pass, false);
        if (!pass.hasTime()) {
            return;
        }
        var missed = readSafely(pass, true);
        boolean deletionPending = true;
        boolean registrationPending = true;

        for (int index = 0; index < BATCH_SIZE; index++) {
            if (index < due.size() && pass.hasTime()) {
                executeSafely(pass, due.get(index));
            }
            if (index < missed.size() && pass.hasTime()) {
                executeSafely(pass, missed.get(index));
            }
            if (deletionPending && pass.hasTime()) {
                deletionPending = synchronizeSafely(pass, DesiredState.ABSENT);
            }
            if (registrationPending && pass.hasTime()) {
                registrationPending = synchronizeSafely(pass, DesiredState.PRESENT);
            }
            if (index == 0 && pass.hasTime()) {
                try {
                    syncStore.removeSynchronizedBatch();
                } catch (RuntimeException failure) {
                    pass.fail("synchronization cleanup", failure);
                }
            }
            if (!pass.hasTime() || (!deletionPending && !registrationPending
                    && index + 1 >= due.size() && index + 1 >= missed.size())) {
                return;
            }
        }
    }

    private List<UUID> readSafely(Pass pass, boolean expired) {
        try {
            return reads.findRecoveryCandidates(expired, BATCH_SIZE);
        } catch (RuntimeException failure) {
            pass.fail(expired ? "expired scan" : "due scan", failure);
            return List.of();
        }
    }

    private boolean synchronizeSafely(Pass pass, DesiredState state) {
        try {
            return switch (synchronization.synchronizeNext(state)) {
                case IDLE -> false;
                case HANDLED -> true;
                case RETRY_REQUIRED -> {
                    // The worker has already persisted the retry and logged its sanitized reason.
                    pass.failures++;
                    yield true;
                }
            };
        } catch (RuntimeException failure) {
            pass.fail(state + " synchronization", failure);
            return false;
        }
    }

    private void executeSafely(Pass pass, UUID paymentId) {
        try {
            execution.execute(paymentId);
        } catch (RuntimeException failure) {
            pass.fail("execution " + paymentId, failure);
            if (pass.hasTime()) {
                try {
                    syncStore.deferRecovery(paymentId);
                } catch (RuntimeException deferralFailure) {
                    pass.fail("execution retry deferral " + paymentId, deferralFailure);
                }
            }
        }
    }

    private static final class Pass {
        private final IntSupplier remainingMillis;
        private int failures;

        private Pass(IntSupplier remainingMillis) {
            this.remainingMillis = remainingMillis;
        }

        private boolean hasTime() {
            return remainingMillis.getAsInt() > MIN_REMAINING_MILLIS;
        }

        private void fail(String step, RuntimeException failure) {
            failures++;
            log.warn("Scheduled payment recovery {} failed ({})", step, failure.getClass().getSimpleName());
        }
    }
}

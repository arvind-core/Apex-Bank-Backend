package com.apexbank.modules.account.application.scheduled;

import com.apexbank.shared.scheduling.Production;
import org.springframework.context.annotation.Conditional;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.Claim;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState;
import com.apexbank.modules.account.infrastructure.scheduling.EventBridgePaymentScheduler;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.core.exception.SdkException;
import lombok.extern.slf4j.Slf4j;

import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@Conditional(Production.SchedulerCondition.class)
@ConditionalOnProperty(
        prefix = "apexbank.scheduling.aws",
        name = "enabled",
        havingValue = "true"
)
public class ScheduledPaymentSyncWorker {

    private final ScheduledPaymentSyncStore store;
    private final EventBridgePaymentScheduler scheduler;

    public enum Outcome { IDLE, HANDLED, RETRY_REQUIRED }

    public Outcome synchronizeNext(DesiredState state) {
        requireNoTransaction();
        return store.claimNext(state).map(this::synchronize).orElse(Outcome.IDLE);
    }

    public void synchronizeAfterCommit(UUID paymentId) {
        try {
            requireNoTransaction();
            store.claimPayment(paymentId).ifPresent(this::synchronize);
        } catch (RuntimeException failure) {
            log.warn(
                    "Payment schedule synchronization deferred for {} ({})",
                    paymentId,
                    failure.getClass().getSimpleName()
            );
        }
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager
                .isActualTransactionActive()) {
            throw new IllegalStateException(
                    "AWS synchronization must run outside a transaction"
            );
        }

    }

    private Outcome synchronize(Claim claim) {
        if (!store.canSynchronize(claim)) {
            store.release(claim);
            return Outcome.HANDLED;
        }

        try {
            if (claim.desiredState() == DesiredState.PRESENT) {
                scheduler.ensurePresent(
                        claim.paymentId(),
                        claim.scheduledAt()
                );
            } else {
                scheduler.ensureAbsent(claim.paymentId());
            }

        } catch (SdkException failure) {
            recordFailure(claim, "AWS_SCHEDULER_REQUEST_FAILED");
            return Outcome.RETRY_REQUIRED;

        } catch (IllegalStateException failure) {
            recordFailure(claim, "AWS_SCHEDULER_STATE_INVALID");
            return Outcome.RETRY_REQUIRED;
        }

        boolean recorded = store.markSynchronized(claim);

        if (!recorded) {
            handleStaleResult(claim);
        }

        return Outcome.HANDLED;
    }

    private void recordFailure(Claim claim, String errorCode) {
        log.warn("Payment schedule {} synchronization for {} deferred ({})",
                claim.desiredState(), claim.paymentId(), errorCode);
        boolean recorded = store.markFailed(
                claim,
                errorCode,
                retryDelaySeconds(claim.attemptCount())
        );

        if (!recorded) {
            handleStaleResult(claim);
        }
    }

    private void handleStaleResult(Claim claim) {
        if (claim.desiredState() == DesiredState.PRESENT) {
            store.requeueAbsence(claim.paymentId());
        }

        store.release(claim);
    }

    static int retryDelaySeconds(int attemptCount) {
        int exponent = Math.min(
                6,
                Math.max(0, attemptCount - 1)
        );

        return Math.min(300, 5 * (1 << exponent));
    }
}

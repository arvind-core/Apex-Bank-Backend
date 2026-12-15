package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.Claim;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState;
import com.apexbank.modules.account.infrastructure.scheduling.EventBridgePaymentScheduler;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import software.amazon.awssdk.core.exception.SdkClientException;

import static com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState.ABSENT;
import static com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState.PRESENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ScheduledPaymentSyncWorkerTest {
    private final ScheduledPaymentSyncStore store = mock(ScheduledPaymentSyncStore.class);
    private final EventBridgePaymentScheduler scheduler = mock(EventBridgePaymentScheduler.class);
    private final ScheduledPaymentSyncWorker worker = new ScheduledPaymentSyncWorker(store, scheduler);
    private final UUID id = UUID.randomUUID();
    private final Instant scheduled = Instant.parse("2030-01-01T12:00:00Z");

    @ParameterizedTest
    @EnumSource(DesiredState.class)
    void synchronizesOutsideAnActiveTransaction(DesiredState state) {
        var claim = ready(state);
        if (state == PRESENT) {
            doAnswer(invocation -> assertOutsideTransaction()).when(scheduler).ensurePresent(id, scheduled);
        } else {
            doAnswer(invocation -> assertOutsideTransaction()).when(scheduler).ensureAbsent(id);
        }
        when(store.markSynchronized(claim)).thenReturn(true);

        assertThat(worker.synchronizeNext(state)).isEqualTo(ScheduledPaymentSyncWorker.Outcome.HANDLED);

        var order = inOrder(store, scheduler);
        order.verify(store).claimNext(state);
        order.verify(store).canSynchronize(claim);
        if (state == PRESENT) {
            order.verify(scheduler).ensurePresent(id, scheduled);
        } else {
            order.verify(scheduler).ensureAbsent(id);
        }
        order.verify(store).markSynchronized(claim);
    }

    @ParameterizedTest
    @EnumSource(DesiredState.class)
    void backsOffOnAnAmbiguousAwsFailure(DesiredState state) {
        var claim = ready(state);
        var timeout = SdkClientException.create("test timeout");
        if (state == PRESENT) {
            doThrow(timeout).when(scheduler).ensurePresent(id, scheduled);
        } else {
            doThrow(timeout).when(scheduler).ensureAbsent(id);
        }
        when(store.markFailed(claim, "AWS_SCHEDULER_REQUEST_FAILED", 10)).thenReturn(true);

        assertThat(worker.synchronizeNext(state)).isEqualTo(ScheduledPaymentSyncWorker.Outcome.RETRY_REQUIRED);

        verify(store).markFailed(claim, "AWS_SCHEDULER_REQUEST_FAILED", 10);
        verify(store, never()).markSynchronized(claim);
        verify(store, never()).requeueAbsence(id);
    }

    @Test
    void requeuesDeletionWhenRegistrationFinishesAfterCancellation() {
        var claim = ready(PRESENT);

        worker.synchronizeNext(PRESENT);

        var order = inOrder(store, scheduler);
        order.verify(scheduler).ensurePresent(id, scheduled);
        order.verify(store).markSynchronized(claim);
        order.verify(store).requeueAbsence(id);
        order.verify(store).release(claim);
    }

    @Test
    void alsoRequeuesAfterAnAmbiguousStaleRegistrationFailure() {
        var claim = ready(PRESENT);
        doThrow(SdkClientException.create("test timeout")).when(scheduler).ensurePresent(id, scheduled);

        worker.synchronizeNext(PRESENT);

        verify(store).markFailed(claim, "AWS_SCHEDULER_REQUEST_FAILED", 10);
        verify(store).requeueAbsence(id);
        verify(store).release(claim);
    }

    @Test
    void releasesAnIneligibleClaimWithoutCallingAws() {
        var claim = ready(PRESENT);
        when(store.canSynchronize(claim)).thenReturn(false);

        worker.synchronizeNext(PRESENT);

        verify(store).release(claim);
        verifyNoInteractions(scheduler);
    }

    @Test
    void rejectsActiveTransactionsBeforeClaimingAndIsolatesPostCommitFailure() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> worker.synchronizeNext(ABSENT)).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(store, scheduler);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        when(store.claimPayment(id)).thenThrow(new IllegalStateException("test database failure"));
        assertThatCode(() -> worker.synchronizeAfterCommit(id)).doesNotThrowAnyException();
        verifyNoInteractions(scheduler);
    }

    @Test
    void retryDelayStartsAtFiveSecondsAndCapsAtFiveMinutes() {
        assertThat(java.util.stream.IntStream.rangeClosed(1, 9)
                .map(ScheduledPaymentSyncWorker::retryDelaySeconds).toArray())
                .containsExactly(5, 10, 20, 40, 80, 160, 300, 300, 300);
        assertThat(ScheduledPaymentSyncWorker.retryDelaySeconds(1_000_000)).isEqualTo(300);
    }

    private Claim ready(DesiredState state) {
        var claim = new Claim(id, scheduled, scheduled.plusSeconds(600), state, 1, 2, UUID.randomUUID(), scheduled);
        when(store.claimNext(state)).thenReturn(Optional.of(claim));
        when(store.canSynchronize(claim)).thenReturn(true);
        return claim;
    }

    private static Void assertOutsideTransaction() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        return null;
    }
}

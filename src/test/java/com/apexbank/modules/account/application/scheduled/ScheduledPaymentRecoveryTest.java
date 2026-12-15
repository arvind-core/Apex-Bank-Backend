package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentReadStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState.ABSENT;
import static com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentSyncStore.DesiredState.PRESENT;
import static com.apexbank.modules.account.application.scheduled.ScheduledPaymentSyncWorker.Outcome.*;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class ScheduledPaymentRecoveryTest {
    private final ScheduledPaymentReadStore reads = mock(ScheduledPaymentReadStore.class);
    private final ExecuteScheduledPayment execution = mock(ExecuteScheduledPayment.class);
    private final ScheduledPaymentSyncWorker sync = mock(ScheduledPaymentSyncWorker.class, invocation -> invocation.getMethod().getReturnType()
            == ScheduledPaymentSyncWorker.Outcome.class ? IDLE : RETURNS_DEFAULTS.answer(invocation));
    private final ScheduledPaymentSyncStore store = mock(ScheduledPaymentSyncStore.class);
    private final ScheduledPaymentRecovery recovery = new ScheduledPaymentRecovery(reads, execution, sync, store);

    @Test
    void successfulIdlePassChecksEveryCategory() {
        assertThatCode(() -> recovery.recover(() -> 180_000)).doesNotThrowAnyException();
        verify(reads).findRecoveryCandidates(false, 10);
        verify(reads).findRecoveryCandidates(true, 10);
        verify(sync).synchronizeNext(ABSENT);
        verify(sync).synchronizeNext(PRESENT);
        verify(store).removeSynchronizedBatch();
        verifyNoInteractions(execution);
    }

    @Test
    void infrastructureOutageFailsTheInvocationWithoutExposingExceptionDetails() {
        var failure = new IllegalStateException("fixture infrastructure details");
        when(reads.findRecoveryCandidates(anyBoolean(), eq(10))).thenThrow(failure);
        when(sync.synchronizeNext(any())).thenThrow(failure);
        when(store.removeSynchronizedBatch()).thenThrow(failure);

        assertThatThrownBy(() -> recovery.recover(() -> 180_000))
                .isInstanceOf(IllegalStateException.class).hasMessage("Scheduled payment recovery incomplete (5 failed steps)")
                .hasNoCause();
        verifyNoInteractions(execution);
        verify(store).removeSynchronizedBatch();
    }

    @Test
    void durablyBackedOffAwsFailureIsReportedAfterOtherOperations() {
        when(sync.synchronizeNext(PRESENT)).thenReturn(RETRY_REQUIRED, HANDLED, IDLE);

        assertThatThrownBy(() -> recovery.recover(() -> 180_000))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1 failed steps");
        verify(sync, times(3)).synchronizeNext(PRESENT);
        verify(store).removeSynchronizedBatch();
    }

    @Test
    void interleavesAndBoundsAllCategoriesEvenWithAFullBacklog() {
        var due = ids();
        var expired = ids();
        when(reads.findRecoveryCandidates(false, 10)).thenReturn(due);
        when(reads.findRecoveryCandidates(true, 10)).thenReturn(expired);
        when(sync.synchronizeNext(ABSENT)).thenReturn(HANDLED);
        when(sync.synchronizeNext(PRESENT)).thenReturn(HANDLED);

        recovery.recover(() -> 180_000);

        var order = inOrder(execution, sync, store);
        for (int index = 0; index < 10; index++) {
            order.verify(execution).execute(due.get(index));
            order.verify(execution).execute(expired.get(index));
            order.verify(sync).synchronizeNext(ABSENT);
            order.verify(sync).synchronizeNext(PRESENT);
            if (index == 0) {
                order.verify(store).removeSynchronizedBatch();
            }
        }
        verifyNoMoreInteractions(execution, sync, store);
    }

    @Test
    void continuesOtherCategoriesAfterAnExecutionAndSynchronizationFailure() {
        var due = UUID.randomUUID();
        var expired = UUID.randomUUID();
        when(reads.findRecoveryCandidates(false, 10)).thenReturn(List.of(due));
        when(reads.findRecoveryCandidates(true, 10)).thenReturn(List.of(expired));
        doThrow(new IllegalStateException()).when(execution).execute(due);
        when(sync.synchronizeNext(ABSENT)).thenThrow(new IllegalStateException());

        assertThatThrownBy(() -> recovery.recover(() -> 180_000))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("2 failed steps").hasNoCause();

        verify(store).deferRecovery(due);
        verify(execution).execute(expired);
        verify(sync).synchronizeNext(PRESENT);
        verify(store).removeSynchronizedBatch();
    }

    @Test
    void stopsBeforeStartingAnotherOperationWhenTimeRunsLow() {
        var remaining = new AtomicInteger(180_000);
        var due = UUID.randomUUID();
        when(reads.findRecoveryCandidates(false, 10)).thenReturn(List.of(due));
        doAnswer(action -> {
            remaining.set(75_000);
            return null;
        }).when(execution).execute(due);

        recovery.recover(remaining::get);

        verify(execution).execute(due);
        verifyNoInteractions(sync, store);
    }

    @Test
    void skipsEveryDatabaseOperationWithInsufficientInitialBudget() {
        recovery.recover(() -> 75_000);
        verifyNoInteractions(reads, execution, sync, store);
    }

    @Test
    void aFailureThatConsumesTheBudgetStillFailsTheInvocation() {
        var remaining = new AtomicInteger(180_000);
        when(reads.findRecoveryCandidates(false, 10)).thenAnswer(invocation -> {
            remaining.set(75_000);
            throw new IllegalStateException();
        });

        assertThatThrownBy(() -> recovery.recover(remaining::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1 failed steps");
        verify(reads, never()).findRecoveryCandidates(true, 10);
        verifyNoInteractions(execution, sync, store);
    }

    private static List<UUID> ids() {
        return IntStream.range(0, 10).mapToObj(index -> UUID.randomUUID()).toList();
    }
}

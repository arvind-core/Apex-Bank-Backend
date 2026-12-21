package com.apexbank.modules.loan.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore.RecoveryCandidate;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationRepository;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.trustscore.application.query.CurrentTrustScore;
import jakarta.persistence.EntityManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LoanOfferRecoveryTest {
    private static final Instant NOW = Instant.parse("2028-01-01T00:00:00Z");
    private final LoanApplicationReadStore reads = mock(LoanApplicationReadStore.class);
    private final ManagerBranchAccess branches = mock(ManagerBranchAccess.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final LoanOfferRecovery recovery = new LoanOfferRecovery(reads, mock(LoanApplicationRepository.class),
            branches, mock(AccountAccess.class), mock(CurrentTrustScore.class), mock(LoanContracts.class),
            mock(AuditRecorder.class), mock(EntityManager.class), Clock.fixed(NOW, ZoneOffset.UTC), transactions);

    @Test
    void stopsAfterDatabaseLossAndReportsOnlyTheFailureCount() {
        failFirst(new DataAccessResourceFailureException("Synthetic private database diagnostic"));

        assertThatThrownBy(() -> recovery.recover(() -> 45_000))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Loan origination recovery incomplete (failed candidates: 1)").hasNoCause();
        verify(branches).lockReviewBranch(any());
    }

    @Test
    void propagatesDiscoveryFailureWithoutOpeningATransaction() {
        var failure = new IllegalStateException("Synthetic scan failure");
        when(reads.recoveryCandidates(NOW, 100)).thenThrow(failure);

        assertThatThrownBy(() -> recovery.recover(() -> 45_000)).isSameAs(failure);
        verifyNoInteractions(transactions, branches);
    }

    @Test
    void stopsOnPostgresCancellation() {
        failFirst(new IllegalStateException(new SQLException("Synthetic private cancellation diagnostic", "57014")));

        assertThatThrownBy(() -> recovery.recover(() -> 45_000))
                .isInstanceOf(CancellationException.class).hasMessage("Loan origination recovery cancelled").hasNoCause();
        verify(branches).lockReviewBranch(any());
    }

    @Test
    void preservesInterruptStatusAndStops() {
        failFirst(new IllegalStateException(new InterruptedException("Synthetic private interrupt diagnostic")));

        try {
            assertThatThrownBy(() -> recovery.recover(() -> 45_000))
                    .isInstanceOf(CancellationException.class).hasMessage("Loan origination recovery interrupted").hasNoCause();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        verify(branches).lockReviewBranch(any());
    }

    @Test
    void propagatesFatalErrors() {
        var failure = new AssertionError("Synthetic fatal error");
        failFirst(failure);

        assertThatThrownBy(() -> recovery.recover(() -> 45_000)).isSameAs(failure);
        verify(branches).lockReviewBranch(any());
    }

    private void failFirst(Throwable failure) {
        var first = new RecoveryCandidate(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var second = new RecoveryCandidate(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        when(reads.recoveryCandidates(NOW, 100)).thenReturn(List.of(first, second));
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(branches.lockReviewBranch(first.branchId())).thenThrow(failure);
    }
}

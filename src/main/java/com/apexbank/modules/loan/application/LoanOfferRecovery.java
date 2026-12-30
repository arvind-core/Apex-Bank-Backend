package com.apexbank.modules.loan.application;

import com.apexbank.shared.scheduling.ProviderCondition;
import org.springframework.context.annotation.Conditional;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.scheduled.LoanOriginationRecoveryRequested;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.customer.domain.identity.Customer;
import com.apexbank.modules.finance.application.central.LoanDisbursementPosting.InsufficientFunds;
import com.apexbank.modules.loan.domain.LoanApplication.Status;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationReadStore.RecoveryCandidate;
import com.apexbank.modules.loan.infrastructure.persistence.LoanApplicationRepository;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.modules.trustscore.application.query.CurrentTrustScore;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CancellationException;
import java.util.function.IntSupplier;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile(LoanOriginationRecoveryRequested.WORKER_PROFILE)
@Conditional(ProviderCondition.class)
@RequiredArgsConstructor
public class LoanOfferRecovery {
    private static final int BATCH_SIZE = 100;
    private static final int MIN_REMAINING_MILLIS = 15_000;

    private final LoanApplicationReadStore reads;
    private final LoanApplicationRepository applications;
    private final ManagerBranchAccess branches;
    private final AccountAccess accounts;
    private final CurrentTrustScore scores;
    private final LoanContracts contracts;
    private final AuditRecorder audit;
    private final EntityManager records;
    private final Clock clock;
    private final PlatformTransactionManager transactions;

    @EventListener
    public void recover(LoanOriginationRecoveryRequested request) {
        recover(request.remainingMillis());
    }

    public int recover(IntSupplier remainingMillis) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Loan origination recovery must run outside a transaction");
        }
        requireNotInterrupted();
        int processed = 0;
        int failures = 0;
        var transaction = new TransactionTemplate(transactions);
        transaction.setTimeout(10);
        for (var candidate : reads.recoveryCandidates(now(), BATCH_SIZE)) {
            requireNotInterrupted();
            if (remainingMillis.getAsInt() < MIN_REMAINING_MILLIS) {
                break;
            }
            try {
                transaction.executeWithoutResult(ignored -> process(candidate));
                processed++;
            } catch (RuntimeException failure) {
                // TransactionTemplate has already handled rollback or commit failure here.
                failures++;
                if (stopAfter(failure)) {
                    break;
                }
            }
        }
        requireNotInterrupted();
        if (failures > 0) {
            throw new IllegalStateException("Loan origination recovery incomplete (failed candidates: " + failures + ")");
        }
        return processed;
    }

    private static boolean stopAfter(RuntimeException failure) {
        boolean databaseUnavailable = false;
        requireNotInterrupted();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof Error error) {
                throw error;
            }
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                requireNotInterrupted();
            }
            if (cause instanceof CancellationException
                    || cause instanceof SQLException sql && "57014".equals(sql.getSQLState())) {
                throw new CancellationException("Loan origination recovery cancelled");
            }
            databaseUnavailable |= cause instanceof CannotCreateTransactionException
                    || cause instanceof DataAccessResourceFailureException
                    || cause instanceof SQLException sql && postgresUnavailable(sql.getSQLState());
        }
        return databaseUnavailable;
    }

    private static boolean postgresUnavailable(String state) {
        return state != null && (state.startsWith("08") || state.equals("57P01")
                || state.equals("57P02") || state.equals("57P03") || state.equals("53300"));
    }

    private static void requireNotInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Loan origination recovery interrupted");
        }
    }

    private void process(RecoveryCandidate candidate) {
        boolean activeBranch = branches.lockReviewBranch(candidate.branchId());
        var applicant = records.find(Customer.class, candidate.customerId());
        var user = records.find(UserAccount.class, applicant.getUserAccountId(), LockModeType.PESSIMISTIC_WRITE);
        records.refresh(applicant, LockModeType.PESSIMISTIC_WRITE);
        var application = applications.lockOwned(candidate.applicationId(), candidate.customerId()).orElse(null);
        Instant now = now();
        if (application == null || application.getStatus() != Status.ACCEPTED_AWAITING_FUNDS
                || !candidate.branchId().equals(application.getBranchId()) || application.getAcceptanceProofRef() == null
                || application.getNextOriginationAttemptAt() == null || now.isBefore(application.getNextOriginationAttemptAt())) {
            return;
        }
        if (!now.isBefore(application.getValidTill())) {
            application.expireAcceptedOffer(now);
            audit.recordSystemEvent("LOAN_OFFER_EXPIRED", "LOAN_APPLICATION", application.getId().toString());
            return;
        }
        if (!activeBranch || user.getStatus() != UserAccountStatus.ACTIVE || user.getRole() != UserRole.CUSTOMER
                || application.isReplacementRequired()) {
            application.deferOrigination(now, false);
            return;
        }
        if (!accounts.lockLoanDestination(candidate.customerId(), candidate.branchId(), application.getDisbursementAccountId())) {
            application.deferOrigination(now, true);
            audit.recordSystemEvent("LOAN_DESTINATION_REPLACEMENT_REQUIRED", "LOAN_APPLICATION", application.getId().toString());
            return;
        }
        var terms = reads.frozenTerms(application.getLoanProductId(), application.getProductVersion());
        if (!terms.permitsApplicant(LoanOffers.age(applicant, now), scores.lock(candidate.customerId()).orElse(0))) {
            application.deferOrigination(now, false);
            return;
        }
        var result = contracts.originate(application, terms, application.getApprovedAmount(), null, null, null, now);
        if (result instanceof InsufficientFunds) {
            application.deferOrigination(now, false);
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

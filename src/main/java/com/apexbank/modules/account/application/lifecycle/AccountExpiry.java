package com.apexbank.modules.account.application.lifecycle;

import java.util.function.BooleanSupplier;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import org.springframework.context.event.EventListener;
import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentLifecycle;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.upi.application.DefaultPhoneUpi;
import com.apexbank.shared.time.DatabaseTime;
import com.apexbank.shared.notification.NotificationType;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class AccountExpiry {
    private final AccountRepository accounts;
    private final AuditRecorder audit;
    private final DefaultPhoneUpi upi;
    private final ScheduledPaymentLifecycle schedules;
    private final DatabaseTime databaseTime;
    private final PlatformTransactionManager transactions;
    private final ApplicationEventPublisher events;

    public Instant now() {
        return databaseTime.now();
    }

    public void reconcile(Account account) {
        if (account.lifecycleDeadline() != null) {
            reconcile(account, now());
        }
    }

    /** The caller holds the account row in its writable transaction. */
    public void reconcile(Account account, Instant now) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Account expiry requires a writable transaction");
        }
        Status before = account.getStatus();
        if (account.expireLifecycle(now)) {
            if (account.getStatus() == Status.CLOSED) {
                upi.clearClosedAccount(account.getCustomerId(), account.getId(), now,
                        customUpis -> schedules.removeForFinalClosure(account.getId(), customUpis));
                events.publishEvent(new AccountClosed(account.getId(), account.getBranchId(), now));
            }
            String event = before == Status.SUSPENDED ? "ACCOUNT_SUSPENSION_EXPIRED" : "ACCOUNT_CLOSURE_COMPLETED";
            audit.recordSystemOutcome(event, "ACCOUNT", account.getId().toString(),
                    AuditState.status(before.name()), AuditState.status(account.getStatus().name()), null,
                    AuditCommunication.customer(before == Status.SUSPENDED ? NotificationType.ACCOUNT_REACTIVATED
                            : NotificationType.ACCOUNT_CLOSURE_COMPLETED, account.getCustomerId(), account.getId()));
        }
    }

    public void expire(UUID accountId, Status status, Instant deadline, Instant generation) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var account = accounts.findByIdForUpdate(accountId).orElse(null);
            if (account != null && account.getStatus() == status && deadline.equals(account.lifecycleDeadline())
                    && generation.equals(account.getUpdatedAt())) {
                reconcile(account, now());
            }
        });
    }

    public void expireBatch() {
        expireBatch(() -> true);
    }

    private void expireBatch(BooleanSupplier canStart) {
        for (var due : accounts.findDueLifecycles(now(), PageRequest.of(0, 100))) {
            if (!canStart.getAsBoolean()) {
                break;
            }
            expire(due.getAccountId(), due.getStatus(), due.getDeadline(), due.getGeneration());
        }
    }

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.ACCOUNT_EXPIRY || !event.canStart()) {
            return;
        }
        expireBatch(event::canStart);
    }
}

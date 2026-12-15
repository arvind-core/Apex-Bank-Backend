package com.apexbank.modules.account.application.lifecycle;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentLifecycle;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.upi.application.DefaultPhoneUpi;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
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
    private final JdbcClient jdbc;
    private final PlatformTransactionManager transactions;
    private final ApplicationEventPublisher events;

    public Instant now() {
        return jdbc.sql("select clock_timestamp()").query(OffsetDateTime.class).single().toInstant();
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
            audit.recordSystemEvent(event, "ACCOUNT", account.getId().toString(),
                    AuditState.status(before.name()), AuditState.status(account.getStatus().name()), null);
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
        for (var due : accounts.findDueLifecycles(now(), PageRequest.of(0, 100))) {
            expire(due.getAccountId(), due.getStatus(), due.getDeadline(), due.getGeneration());
        }
    }
}

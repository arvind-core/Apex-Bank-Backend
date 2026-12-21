package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.ScheduledPayment;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class ScheduledPaymentLifecycle {
    private static final String REMOVED = "SCHEDULED_PAYMENT_REMOVED";
    private static final String ENTITY = "SCHEDULED_PAYMENT";

    private final ScheduledPaymentRepository payments;
    private final AuditRecorder audit;

    /** Creation takes both account locks, so this check is stable while the affected account is locked. */
    public void requireCompatibleSuspension(UUID account, Instant now, Instant until) {
        if (payments.conflictsWithSuspension(account, now, until)) {
            throw new ApexBankException("ACCOUNT_SUSPENSION_NOT_ALLOWED", HttpStatus.CONFLICT,
                    "The account cannot be suspended while an incompatible scheduled payment exists.");
        }
    }

    /** Hold the owner/customer and original account and UPI locks before retiring a custom or phone UPI. */
    public void removeForSourceUpiDeletion(AuthenticatedIdentity actor, UUID customer, UUID upi, UUID branch,
                                           boolean confirmed) {
        removeForSourceUpiDeletion(actor, customer, upi, branch, confirmed, false, ignored -> {});
    }

    /** Authorizes the locked set of unexecuted source instructions before replacing a phone identity. */
    public int removeForSourceUpiDeletion(AuthenticatedIdentity actor, UUID customer, UUID upi, UUID branch,
                                          boolean confirmed, Consumer<List<UUID>> authorize) {
        return removeForSourceUpiDeletion(actor, customer, upi, branch, confirmed, true, authorize);
    }

    private int removeForSourceUpiDeletion(AuthenticatedIdentity actor, UUID customer, UUID upi, UUID branch,
                                           boolean confirmed, boolean unexecutedOnly, Consumer<List<UUID>> authorize) {
        var affected = payments.lockUpiDeletionRows(upi).stream()
                .filter(row -> customer.equals(row.getSourceCustomerId()) && upi.equals(row.getSourceUpiId()))
                .filter(row -> !unexecutedOnly || row.getStatus() == ScheduledPayment.Status.SCHEDULED
                        || row.getStatus() == ScheduledPayment.Status.PROCESSING)
                .toList();
        requireSourceDeletionConsent(affected.size(), confirmed);
        authorize.accept(affected.stream().map(ScheduledPayment::getId).toList());
        remove(actor, branch, affected, "SOURCE_UPI_DELETED");
        return affected.size();
    }

    public void requireSourceDeletionConsent(int count, boolean confirmed) {
        if (count > 0 && !confirmed) {
            throw new ApexBankException("SCHEDULED_PAYMENT_DELETION_CONFIRMATION_REQUIRED", HttpStatus.CONFLICT,
                    "Deleting this UPI also deletes the scheduled payments that use it to send money.",
                    Map.of("affectedScheduledPaymentCount", count));
        }
    }

    /** The Manager already holds the branch authorization and account locks. */
    public void removeForManagerSuspension(AuthenticatedIdentity manager, Account account, Instant now, Instant until) {
        remove(manager, account.getBranchId(), payments.lockSuspensionSources(account.getId(), now, until),
                "MANAGER_ACCOUNT_SUSPENSION");
    }

    public void removeForClosureApproval(AuthenticatedIdentity manager, Account account) {
        remove(manager, account.getBranchId(), payments.lockAccountSources(account.getId()), "ACCOUNT_CLOSURE_APPROVED");
    }

    /** Hold the closed account and all its UPI locks before locking the FK targets of impending custom UPI deletes. */
    public void removeForFinalClosure(UUID account, List<UUID> customUpis) {
        var locked = customUpis.isEmpty() ? payments.lockAccountSources(account)
                : payments.lockClosureRows(account, customUpis);
        for (var row : locked) {
            if (account.equals(row.getSourceAccountId())) {
                payments.delete(row);
                audit.recordSystemOutcome(REMOVED, ENTITY, row.getId().toString(), null, state(row), "ACCOUNT_CLOSED",
                        AuditCommunication.user(NotificationType.SCHEDULE_REMOVED, row.getSourceUserAccountId(), row.getId()));
            }
        }
    }

    private void remove(AuthenticatedIdentity actor, UUID branch, List<ScheduledPayment> rows, String reason) {
        for (var row : rows) {
            payments.delete(row);
            audit.recordActorOutcome(actor.userId(), actor.role(), branch, REMOVED, ENTITY, row.getId().toString(),
                    null, state(row), reason,
                    AuditCommunication.user(NotificationType.SCHEDULE_REMOVED, row.getSourceUserAccountId(), row.getId()));
        }
    }

    private static AuditState state(ScheduledPayment row) {
        return AuditState.scheduledPayment(row.getSourceCustomerId(), row.getSourceAccountId(), "REMOVED", null);
    }
}

package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.ScheduledPayment;
import com.apexbank.modules.account.domain.ScheduledPayment.Status;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentReadStore;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.ScheduledPaymentCredentials;
import com.apexbank.modules.auth.application.identity.ScheduledPaymentCredentials.Revisions;
import com.apexbank.modules.finance.application.central.TransferFunds;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.LockedMapping;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.notification.NotificationType;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class ExecuteScheduledPayment {
    private final ScheduledPaymentRepository payments;
    private final ScheduledPaymentReadStore reads;
    private final ScheduledPaymentCredentials credentials;
    private final ExecuteAccountTransfer transfers;
    private final UpiRecipients upis;
    private final AccountExpiry time;
    private final TransferFunds transfer;
    private final AuditRecorder audit;
    private final PlatformTransactionManager transactions;

    /** Executes one authoritative instruction. Transient or unexpected failures propagate for safe redelivery. */
    public void execute(UUID scheduledPaymentId) {
        Objects.requireNonNull(scheduledPaymentId);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Scheduled payment execution owns its transaction");
        }
        var transaction = new TransactionTemplate(transactions);
        transaction.setTimeout(20);

        transaction.executeWithoutResult(tx -> {
            reads.configureExecutionTimeouts();
            if (!executeLocked(scheduledPaymentId)) {
                // PostgreSQL's wall clock moved behind scheduledAt while waiting for financial locks.
                tx.setRollbackOnly();
            }
        });
    }

    private boolean executeLocked(UUID id) {
        var candidate = reads.observeDue(id).orElse(null);
        if (candidate == null) {
            return true;
        }
        var current = credentials.lockCurrent(candidate.user(), candidate.customer()).orElse(null);
        var participants = transfers.lockAccounts(candidate.sourceAccount(), candidate.receiverAccount(), candidate.customer(), true);
        var mappings = upis.lockScheduledMappings(candidate.sourceUpi(), candidate.receiverUpi());

        // UPI deletion may lock this row through SET NULL. Never acquire it before the account and UPI locks.
        var payment = payments.lock(id).orElse(null);
        Instant now = time.now();
        if (payment == null || payment.getStatus() != Status.SCHEDULED) {
            return true;
        }
        if (now.isBefore(payment.getScheduledAt())) {
            return false;
        }
        if (!candidate.user().equals(payment.getSourceUserAccountId())
                || !candidate.customer().equals(payment.getSourceCustomerId())
                || !candidate.sourceAccount().equals(payment.getSourceAccountId())
                || !candidate.receiverAccount().equals(payment.getReceiverAccountId())
                || !candidate.sourceUpi().equals(payment.getSourceUpiIdentity())
                || !candidate.receiverUpi().equals(payment.getReceiverUpiIdentity())) {
            throw new IllegalStateException("Immutable scheduled payment routing changed");
        }
        payment.begin(now);
        payments.flush();
        if (now.isAfter(payment.getExecutionDeadline())) {
            finish(payment, "SCHEDULE_EXPIRED", null);
            return true;
        }
        if (current == null || !current.equals(new Revisions(payment.getPinRevision(), payment.getAuthRevision()))) {
            finish(payment, "SOURCE_AUTHORIZATION_INVALIDATED", null);
            return true;
        }
        var source = matchingAccount(participants, payment.getSourceAccountId(), payment.getSourceCustomerId());
        var receiver = matchingAccount(participants, payment.getReceiverAccountId(), payment.getReceiverCustomerId());
        String invalid = invalidParties(payment, source, receiver, mappings, now);
        if (invalid != null) {
            finish(payment, invalid, null);
            return true;
        }

        // Only expired suspensions can be eligible here. They reconcile without touching UPI or other schedule rows.
        time.reconcile(source, now);
        time.reconcile(receiver, now);
        var result = transfers.postScheduled(source, receiver, Money.positive(payment.getAmount()), payment.getRemark(),
                Money.nonnegative(payment.getAuthorizedFee()), payment.isOtpAuthorized(),
                payment.getScheduledAt(), payment.getExecutionDeadline(), now);
        if ("SCHEDULE_NOT_DUE".equals(result.rejection())) {
            return false;
        }
        if (result.rejection() != null) {
            finish(payment, result.rejection(), null);
        } else {
            payments.flush();
            var receipt = transfer.read(result.eventId(), payment.getSourceCustomerId());
            finish(payment, receipt.failureReason(), receipt.transactionReference());
        }
        return true;
    }

    private String invalidParties(ScheduledPayment payment, Account source, Account receiver,
                                  List<LockedMapping> mappings, Instant now) {
        if (mappings.stream().noneMatch(m -> m.matches(payment.getSourceUpiId(), payment.getSourceAccountId(),
                payment.getSourceCustomerId(), payment.getSourceUpiSnapshot()))) {
            return "SOURCE_UPI_INVALIDATED";
        }
        String phone = payment.getReceiverPhoneSnapshot();
        boolean mapped = mappings.stream().anyMatch(m -> m.matches(payment.getReceiverUpiId(),
                payment.getReceiverAccountId(), payment.getReceiverCustomerId(), payment.getReceiverUpiSnapshot())
                && (phone == null || m.defaultPhone() && m.address().startsWith(phone + "@")));
        if (!mapped || phone != null && !reads.matchesCustomerPhone(payment.getReceiverCustomerId(), phone)) {
            return "RECIPIENT_ADDRESS_CHANGED";
        }
        if (source == null || !ScheduledPayments.eligible(source, now)) {
            return "SOURCE_ACCOUNT_NOT_ELIGIBLE";
        }
        if (receiver == null || !ScheduledPayments.eligible(receiver, now)) {
            return "RECEIVER_ACCOUNT_NOT_ELIGIBLE";
        }
        return null;
    }

    private static Account matchingAccount(List<Account> accounts, UUID account, UUID customer) {
        return accounts.stream().filter(row -> account.equals(row.getId()) && customer.equals(row.getCustomerId()))
                .findFirst().orElse(null);
    }

    private void finish(ScheduledPayment payment, String failure, String reference) {
        payment.finish(failure == null, time.now());
        String action = switch (payment.getStatus()) {
            case SUCCESS -> "SCHEDULED_PAYMENT_SUCCEEDED";
            case FAILED -> "SCHEDULE_EXPIRED".equals(failure) ? "SCHEDULED_PAYMENT_MISSED" : "SCHEDULED_PAYMENT_FAILED";
            default -> throw new IllegalStateException("Payment has no terminal status");
        };
        var type = switch (failure) {
            case null -> NotificationType.SCHEDULE_SUCCEEDED;
            case "SCHEDULE_EXPIRED" -> NotificationType.SCHEDULE_MISSED;
            case "RECIPIENT_ADDRESS_CHANGED" -> NotificationType.SCHEDULE_RECIPIENT_INVALID;
            default -> NotificationType.SCHEDULE_FAILED;
        };
        audit.recordSystemOutcome(action, "SCHEDULED_PAYMENT", payment.getId().toString(), null,
                AuditState.scheduledPayment(payment.getSourceCustomerId(), payment.getSourceAccountId(),
                        payment.getStatus().name(), reference), failure,
                AuditCommunication.user(type, payment.getSourceUserAccountId(), payment.getId()));
        payments.delete(payment);
    }
}

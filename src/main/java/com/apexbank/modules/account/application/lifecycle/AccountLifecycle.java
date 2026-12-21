package com.apexbank.modules.account.application.lifecycle;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentLifecycle;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Operation;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.organization.application.management.ManagerBranchAccess;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class AccountLifecycle {
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess access;
    private final AccountExpiry expiry;
    private final ManagerBranchAccess managerBranches;
    private final IdempotencyService idempotency;
    private final ObjectProvider<CustomerAccountOtp> otpProvider;
    private final AuditRecorder audit;
    private final ScheduledPaymentLifecycle schedules;
    private final org.springframework.context.ApplicationEventPublisher events;

    public Challenge start(AuthenticatedIdentity identity, UUID accountId, Operation operation, Integer hours,
                           String key, String ip) {
        Duration duration = customerDuration(operation, hours);
        return otp().start(identity, accountId, operation, hours, key, ip, () -> {
            var account = access.lockOwnedAccount(identity, accountId);
            Instant now = expiry.now();
            expiry.reconcile(account, now);
            requireAllowed(account, operation, true);
            if (operation == Operation.SUSPEND) {
                schedules.requireCompatibleSuspension(accountId, now, now.plus(duration));
                events.publishEvent(new AccountPaymentSourceCheck(accountId, AccountPaymentSourceCheck.Operation.SUSPENSION));
            }
            return generation(account);
        });
    }

    public Challenge verify(AuthenticatedIdentity identity, UUID accountId, UUID challenge, String code, String ip) {
        return otp().verify(identity, accountId, challenge, code, ip, () -> {
            var account = access.lockOwnedAccount(identity, accountId);
            expiry.reconcile(account);
            return generation(account);
        });
    }

    @Transactional
    public State changeCustomer(AuthenticatedIdentity identity, UUID accountId, Operation operation, Integer hours,
                                String key, UUID challenge) {
        Duration duration = customerDuration(operation, hours);
        String action = action(operation);
        var request = RequestFingerprint.builder(action).uuid("accountId", accountId);
        var fingerprint = (hours == null ? request.absent("durationHours") : request.longValue("durationHours", hours)).build();
        var account = access.lockOwnedAccount(identity, accountId);
        var claim = idempotency.execute(IdempotencyService.Scope.authenticated(identity.userId(), action), key, fingerprint,
                RETENTION, () -> {
                    Instant now = expiry.now();
                    boolean cooling = account.getStatus() == Status.CLOSURE_COOLING;
                    expiry.reconcile(account, now);
                    if (cooling && account.getStatus() == Status.CLOSED && operation == Operation.REACTIVATE) {
                        throw conflict("REACTIVATION_WINDOW_EXPIRED", "The closure cooling period has ended.");
                    }
                    requireAllowed(account, operation, true);
                    if (operation == Operation.SUSPEND) {
                        schedules.requireCompatibleSuspension(accountId, now, now.plus(duration));
                events.publishEvent(new AccountPaymentSourceCheck(accountId, AccountPaymentSourceCheck.Operation.SUSPENSION));
                    }
                    otp().consume(identity, accountId, generation(account), operation, hours, key, challenge);
                    apply(identity, account, operation, duration, null, now);
                    return accountId;
                });
        if (claim.replayed()) {
            expiry.reconcile(account);
        }
        return State.from(account);
    }

    @Transactional
    public State changeManager(AuthenticatedIdentity identity, UUID branchId, UUID accountId, Operation operation,
                               Duration duration, String reason, String key) {
        if (operation == Operation.SUSPEND) {
            requireValidDuration(duration);
            reason = requireReason(reason);
        }
        managerBranches.lockAuthorizedBranch(identity, branchId);
        var account = access.lockAccountAtBranch(branchId, accountId);
        String action = action(operation);
        String auditReason = reason;
        var request = RequestFingerprint.builder(action).uuid("accountId", accountId).uuid("branchId", branchId);
        if (duration != null) {
            request.longValue("durationHours", duration.toHours()).text("reason", auditReason);
        }
        var claim = idempotency.execute(IdempotencyService.Scope.authenticated(identity.userId(), action), key, request.build(),
                RETENTION, () -> {
                    Instant now = expiry.now();
                    expiry.reconcile(account, now);
                    requireAllowed(account, operation, false);
                    if (operation == Operation.SUSPEND) {
                        events.publishEvent(new AccountPaymentSourceCheck(accountId, AccountPaymentSourceCheck.Operation.SUSPENSION));
                        schedules.removeForManagerSuspension(identity, account, now, now.plus(duration));
                    }
                    apply(identity, account, operation, duration, auditReason, now);
                    return accountId;
                });
        if (claim.replayed()) {
            expiry.reconcile(account);
        }
        return State.from(account);
    }

    private void apply(AuthenticatedIdentity identity, Account account, Operation operation, Duration duration,
                       String reason, Instant now) {
        Status before = account.getStatus();
        if (operation == Operation.SUSPEND) {
            account.suspend(duration, now);
        } else if (before != Status.ACTIVE) {
            account.reactivate(now);
        } else {
            return;
        }
        audit.recordActorOutcome(identity.userId(), identity.role(), account.getBranchId(), action(operation), "ACCOUNT",
                account.getId().toString(), AuditState.status(before.name()), AuditState.status(account.getStatus().name()),
                reason, AuditCommunication.customer(operation == Operation.SUSPEND
                        ? NotificationType.ACCOUNT_SUSPENDED : NotificationType.ACCOUNT_REACTIVATED,
                        account.getCustomerId(), account.getId()));
    }

    private static void requireAllowed(Account account, Operation operation, boolean customer) {
        Status status = account.getStatus();
        if (operation == Operation.SUSPEND && status != Status.ACTIVE) {
            throw conflict("ACCOUNT_NOT_ELIGIBLE_FOR_SUSPENSION", "The account cannot be suspended in its current state.");
        }
        if (operation == Operation.REACTIVATE && status == Status.CLOSED) {
            throw conflict("ACCOUNT_CLOSED", "A closed account cannot be reactivated.");
        }
        if (operation == Operation.REACTIVATE && status == Status.CLOSURE_COOLING && !customer) {
            throw conflict("ACCOUNT_NOT_REACTIVATABLE", "Only the customer can cancel closure cooling.");
        }
    }

    private static Duration customerDuration(Operation operation, Integer hours) {
        if (operation == Operation.SUSPEND) {
            return requireValidDuration(hours == null ? null : Duration.ofHours(hours));
        }
        if (hours != null) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                    "Reactivation does not accept a suspension duration.");
        }
        return null;
    }

    private static Duration requireValidDuration(Duration duration) {
        if (duration == null || duration.isZero() || duration.isNegative() || duration.compareTo(Account.MAX_SUSPENSION) > 0) {
            throw new ApexBankException("SUSPENSION_DURATION_INVALID", HttpStatus.BAD_REQUEST,
                    "Suspension duration must be positive and at most 90 days.");
        }
        return duration;
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500 || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "A valid suspension reason is required.");
        }
        return reason.strip();
    }

    private CustomerAccountOtp otp() {
        var otp = otpProvider.getIfAvailable();
        if (otp == null) {
            throw new ApexBankException("OTP_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Verification is temporarily unavailable.");
        }
        return otp;
    }

    private static String generation(Account account) {
        return account.getStatus() + ":" + account.getUpdatedAt() + ":" + account.lifecycleDeadline();
    }

    private static String action(Operation operation) {
        return operation == Operation.SUSPEND ? "ACCOUNT_SUSPENDED" : "ACCOUNT_REACTIVATED";
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    public record State(UUID accountId, Status status, Instant suspendedUntil) {
        static State from(Account account) {
            return new State(account.getId(), account.getStatus(), account.getSuspendedUntil());
        }
    }
}

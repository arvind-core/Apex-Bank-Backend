package com.apexbank.modules.account.application.mapping;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentLifecycle;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.upi.application.CustomUpis;
import com.apexbank.modules.upi.application.CustomUpis.Details;
import com.apexbank.modules.upi.domain.identity.UpiType;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ManageCustomUpis {
    private static final String CREATE = "CUSTOM_UPI_CREATION";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess access;
    private final CustomUpis upis;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final ScheduledPaymentLifecycle schedules;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Details> list(AuthenticatedIdentity actor) {
        return upis.list(access.requireReadableCustomer(actor));
    }

    @Transactional
    public Details create(AuthenticatedIdentity actor, UUID accountId, String prefix, String key) {
        String normalized = CustomUpis.normalizePrefix(prefix);
        UUID customer = access.lockCustomer(actor);
        var fingerprint = RequestFingerprint.builder(CREATE).uuid("accountId", accountId)
                .text("prefix", normalized).build();
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), CREATE), key,
                fingerprint, RETENTION, () -> {
                    var account = access.lockEligibleAccount(customer, accountId);
                    UUID id = upis.create(customer, accountId, normalized);
                    audit.recordActorEvent(actor.userId(), actor.role(), account.branchId(), CREATE, "UPI", id.toString());
                    return id;
                });
        return upis.find(customer, result.resultReference())
                .filter(upi -> upi.type() == UpiType.CUSTOM && accountId.equals(upi.accountId()))
                .orElseThrow(() -> new ApexBankException("UPI_REMOVED", HttpStatus.GONE,
                        "The custom UPI created by this request has been removed."));
    }

    @Transactional
    public Details setPrimary(AuthenticatedIdentity actor, UUID upiId) {
        UUID customer = access.lockCustomer(actor);
        var upi = upis.requireOwnedCustom(customer, upiId);
        var account = access.lockEligibleAccount(customer, upi.accountId());
        if (upi.isPrimary()) {
            return upi;
        }
        var selected = upis.setPrimary(customer, upiId);
        audit.recordActorEvent(actor.userId(), actor.role(), account.branchId(),
                "CUSTOM_UPI_PRIMARY_SET", "UPI", upiId.toString());
        return selected;
    }

    @Transactional
    public void delete(AuthenticatedIdentity actor, UUID upiId) {
        delete(actor, upiId, false);
    }

    @Transactional
    public void delete(AuthenticatedIdentity actor, UUID upiId, boolean confirmScheduledPaymentDeletion) {
        UUID customer = access.lockCustomer(actor);
        var owned = upis.requireOwnedCustom(customer, upiId);
        var account = access.lockOwnedAccount(customer, owned.accountId());
        upis.lockForDeletion(customer, upiId, account.getId());
        schedules.removeForSourceUpiDeletion(actor, customer, upiId, account.getBranchId(), confirmScheduledPaymentDeletion);
        upis.delete(customer, upiId);
        audit.recordActorEvent(actor.userId(), actor.role(), null, "CUSTOM_UPI_DELETED", "UPI", upiId.toString());
    }
}

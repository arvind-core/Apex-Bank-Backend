package com.apexbank.modules.account.application.transfer;

import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.finance.application.central.TransferFunds;
import com.apexbank.modules.finance.application.central.TransferFunds.AccountSnapshot;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.finance.application.central.TransferFunds.Receipt;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ExecuteAccountTransfer {
    private static final String OPERATION = "IMMEDIATE_TRANSFER";
    private static final Duration RETENTION = Duration.ofDays(1);
    private final AccountAccess access;
    private final AccountRepository accounts;
    private final AccountExpiry expiry;
    private final TransferFunds transfer;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;

    @Transactional
    public Receipt execute(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, Method method,
                           BigDecimal amount, String remark, String key) {
        Money principal = positiveMoney(amount);
        String note = normalizeRemark(remark);
        UUID customer = access.lockCustomer(actor);
        var request = RequestFingerprint.builder(OPERATION).uuid("sourceAccountId", sourceId)
                .uuid("destinationAccountId", destinationId).text("method", method.name()).decimal("amount", principal.value());
        if (note == null) {
            request.absent("remark");
        } else {
            request.text("remark", note);
        }
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), OPERATION), key,
                request.build(), RETENTION, () -> post(actor, customer, sourceId, destinationId, method, principal, note));
        return transfer.read(result.resultReference(), customer);
    }

    private UUID post(AuthenticatedIdentity actor, UUID customer, UUID sourceId, UUID destinationId, Method method,
                      Money amount, String remark) {
        var locked = accounts.lockForTransfer(sourceId, destinationId, customer, method != Method.OWN_ACCOUNT);
        var source = locked.stream().filter(a -> a.getId().equals(sourceId) && a.getCustomerId().equals(customer))
                .findFirst().orElseThrow(() -> denied("SOURCE_ACCOUNT_NOT_FOUND", "Source account not found."));
        if (sourceId.equals(destinationId)) {
            throw new ApexBankException("SAME_ACCOUNT_TRANSFER", HttpStatus.BAD_REQUEST, "Select a different destination.");
        }
        var destination = locked.stream().filter(a -> a.getId().equals(destinationId)
                        && (method != Method.OWN_ACCOUNT || a.getCustomerId().equals(customer)))
                .findFirst().orElseThrow(() -> denied("DESTINATION_ACCOUNT_NOT_FOUND", "Destination account not found."));
        var now = expiry.now();
        expiry.reconcile(source, now);
        expiry.reconcile(destination, now);
        if (source.getStatus() != Account.Status.ACTIVE) {
            throw new ApexBankException("SOURCE_ACCOUNT_NOT_ELIGIBLE", HttpStatus.CONFLICT, "Source account is unavailable.");
        }
        if (destination.getStatus() != Account.Status.ACTIVE) {
            throw denied("DESTINATION_ACCOUNT_NOT_FOUND", "Destination account is unavailable.");
        }
        var instruction = new TransferFunds.Instruction(snapshot(source), snapshot(destination), method, amount, remark, now);
        UUID event = transfer.execute(instruction, (debit, credit, timestamp) -> {
            source.applyTransferDelta(debit, timestamp);
            destination.applyTransferDelta(credit, timestamp);
        });
        audit.recordActorEvent(actor.userId(), actor.role(), source.getBranchId(), OPERATION,
                "FINANCIAL_TRANSACTION", event.toString());
        return event;
    }

    private static AccountSnapshot snapshot(Account account) {
        return new AccountSnapshot(account.getId(), account.getCustomerId(), account.getBranchId(),
                account.getAccountNumber(), account.balance());
    }

    private static Money positiveMoney(BigDecimal amount) {
        try {
            return Money.positive(amount);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ApexBankException("INVALID_TRANSFER_AMOUNT", HttpStatus.BAD_REQUEST, "A positive cent-exact transfer amount is required.");
        }
    }

    private static String normalizeRemark(String remark) {
        if (remark == null || remark.isBlank()) {
            return null;
        }
        if (remark.length() > 500 || remark.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid transfer remark.");
        }
        return remark.strip();
    }

    private static ApexBankException denied(String code, String message) {
        return new ApexBankException(code, HttpStatus.NOT_FOUND, message);
    }
}

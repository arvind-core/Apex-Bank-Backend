package com.apexbank.modules.finance.application.central;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.finance.domain.money.Money;
import com.apexbank.modules.finance.infrastructure.persistence.CentralLedgerHistory;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@EnableConfigurationProperties(CentralLedgerProperties.class)
public class InjectCentralFunds {
    private static final String OPERATION = "CENTRAL_FUND_INJECTION";

    private final CurrentIdentityService identities;
    private final IdempotencyService idempotency;
    private final CentralLedgerPosting posting;
    private final CentralLedgerHistory history;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;
    private final CentralLedgerProperties properties;

    InjectCentralFunds(CurrentIdentityService identities, IdempotencyService idempotency,
                       CentralLedgerPosting posting, CentralLedgerHistory history, AuditRecorder audit,
                       PlatformTransactionManager transactions, CentralLedgerProperties properties) {
        this.identities = identities;
        this.idempotency = idempotency;
        this.posting = posting;
        this.history = history;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
        this.properties = properties;
    }

    public Result inject(AuthenticatedIdentity identity, String key, BigDecimal amount, String reason) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException("Central Ledger injection owns the transaction boundary");
        }
        var instruction = validate(amount, reason);
        var fingerprint = RequestFingerprint.builder(OPERATION)
                .decimal("amount", instruction.amount().value()).text("reason", instruction.reason()).build();
        try {
            return transaction.execute(status -> {
                UUID actor = identities.lockEligibleAdmin(identity);
                var execution = idempotency.execute(IdempotencyService.Scope.authenticated(actor, OPERATION), key,
                        fingerprint, retention(), () -> postAndAudit(actor, instruction));
                var recorded = history.findInjection(execution.resultReference())
                        .orElseThrow(() -> new IllegalStateException("Financial result is missing"));
                return new Result(recorded.transactionReference(), recorded.amount(), recorded.resultingBalance(),
                        recorded.transactionAt());
            });
        } catch (TransientDataAccessException | DataAccessResourceFailureException | CannotCreateTransactionException e) {
            throw unavailable();
        }
    }

    private UUID postAndAudit(UUID actor, CentralLedgerPosting.CapitalInjection instruction) {
        var result = posting.post(instruction);
        audit.recordActorEvent(actor, "ADMIN", null, OPERATION, "FINANCIAL_TRANSACTION", result.reference(),
                AuditState.centralLedgerBalance(result.previousBalance().value()),
                AuditState.centralLedgerBalance(result.resultingBalance().value()), instruction.reason());
        return result.transactionId();
    }

    private Duration retention() {
        Duration retention = properties.injectionRetention();
        if (retention == null || retention.compareTo(Duration.of(1, ChronoUnit.MICROS)) < 0) {
            throw unavailable();
        }
        return retention;
    }

    private static CentralLedgerPosting.CapitalInjection validate(BigDecimal amount, String reason) {
        if (amount == null || reason == null) {
            throw invalid();
        }
        String normalized = reason.strip();
        if (normalized.codePoints().allMatch(Character::isSpaceChar) || normalized.codePoints().anyMatch(value ->
                Character.isISOControl(value) || value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE)) {
            throw invalid();
        }
        try {
            return new CentralLedgerPosting.CapitalInjection(Money.positive(amount), normalized);
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid fund injection request.");
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.SERVICE_UNAVAILABLE,
                "Central Ledger injection is temporarily unavailable.");
    }

    public record Result(String transactionReference, BigDecimal amount, BigDecimal resultingBalance,
                         Instant transactionAt) {
    }
}

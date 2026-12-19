package com.apexbank.modules.finance.application.central;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.infrastructure.persistence.CentralLedgerHistory;
import com.apexbank.modules.finance.infrastructure.persistence.LedgerAccountRepository;
import com.apexbank.shared.config.ApexBankProperties;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadCentralLedger {
    private final CurrentIdentityService identities;
    private final LedgerAccountRepository accounts;
    private final CentralLedgerHistory history;
    private final ApexBankProperties properties;

    ReadCentralLedger(CurrentIdentityService identities, LedgerAccountRepository accounts,
                      CentralLedgerHistory history, ApexBankProperties properties) {
        this.identities = identities;
        this.accounts = accounts;
        this.history = history;
        this.properties = properties;
    }

    public Position position(AuthenticatedIdentity identity) {
        identities.requireEligibleAdmin(identity);
        var account = accounts.findByAccountCode(LedgerAccount.CENTRAL_FUNDING)
                .filter(position -> position.canPost(LedgerAccount.Type.ASSET))
                .orElseThrow(() -> new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.SERVICE_UNAVAILABLE,
                        "The Central Ledger position is unavailable."));
        return new Position(account.balance().value(), "INR", account.updatedAt());
    }

    public Movements movements(AuthenticatedIdentity identity, MovementQuery query) {
        identities.requireEligibleAdmin(identity);
        Instant start = query.from() == null ? null
                : query.from().atStartOfDay(properties.businessTimeZone()).toInstant();
        Instant end = query.to() == null ? null
                : query.to().plusDays(1).atStartOfDay(properties.businessTimeZone()).toInstant();
        String type = query.type() == null ? null : query.type().name();
        var stored = history.findMovements(start, end, type, query.ascending(),
                (long) query.page() * query.pageSize(), query.pageSize());
        List<Movement> movements = stored.items().stream().map(row -> new Movement(row.transactionReference(),
                row.movementType(), row.resultingBalance().compareTo(row.previousBalance()) > 0 ? "INCREASE" : "DECREASE",
                row.amount(), row.previousBalance(), row.resultingBalance(), row.reason(), row.transactionAt()))
                .toList();
        long totalPages = stored.total() == 0 ? 0 : (stored.total() - 1) / query.pageSize() + 1;
        return new Movements(movements, query.page(), query.pageSize(), stored.total(), totalPages);
    }

    public record Position(BigDecimal balance, String currency, Instant positionAt) {
    }

    public enum MovementType { CENTRAL_FUND_INJECTION, BRANCH_INITIAL_FUNDING, BRANCH_FUNDING_APPROVAL, BRANCH_FUNDS_RETURN, ACCOUNT_INITIAL_FUNDING, CREDIT_CARD_CREDIT_SETTLEMENT }

    public record MovementQuery(int page, int pageSize, LocalDate from, LocalDate to, boolean ascending,
                                MovementType type) {
        public MovementQuery {
            if (page < 0 || pageSize < 1 || pageSize > 100 || from != null && to != null && from.isAfter(to)) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid movement parameters.");
            }
        }
    }

    public record Movement(String transactionReference, String movementType, String direction, BigDecimal amount,
                           BigDecimal previousBalance, BigDecimal resultingBalance, String reason, Instant transactionAt) {
        @Override
        public String toString() {
            return "Movement[REDACTED]";
        }
    }

    public record Movements(List<Movement> items, int page, int pageSize, long totalElements, long totalPages) {
    }
}

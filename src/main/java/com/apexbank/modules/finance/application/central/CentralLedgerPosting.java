package com.apexbank.modules.finance.application.central;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.apexbank.modules.finance.domain.ledger.CentralLedgerMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.LedgerEntry;
import com.apexbank.modules.finance.domain.ledger.PostingLine;
import com.apexbank.modules.finance.domain.money.Money;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.modules.finance.infrastructure.persistence.LedgerAccountRepository;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
class CentralLedgerPosting {
    private final LedgerAccountRepository accounts;
    private final EntityManager records;
    private final Clock clock;

    CentralLedgerPosting(LedgerAccountRepository accounts, EntityManager records, Clock clock) {
        this.accounts = accounts;
        this.records = records;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    PostedInjection post(CapitalInjection instruction) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Posting requires a writable transaction");
        }
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.SYSTEM_CAPITAL));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var capital = requireAccount(locked, LedgerAccount.SYSTEM_CAPITAL, LedgerAccount.Type.EQUITY);
        var lines = List.of(new PostingLine(central, EntrySide.DEBIT, instruction.amount()),
                new PostingLine(capital, EntrySide.CREDIT, instruction.amount()));
        PostingLine.requireBalanced(lines);

        Instant timestamp = latest(clock.instant().truncatedTo(ChronoUnit.MICROS),
                latest(central.updatedAt(), capital.updatedAt()));
        Money previousBalance = central.balance();
        applyEntries(lines, timestamp);
        Money resultingBalance = central.balance();

        UUID id = UUID.randomUUID();
        String reference = "FT-" + id;
        var event = new FinancialTransaction(id, reference, FinancialTransaction.Type.CENTRAL_FUND_INJECTION,
                FinancialTransaction.Status.SUCCESS, instruction.amount(), timestamp, timestamp,
                instruction.reason(), null);
        records.persist(event);
        records.flush();
        records.persist(new TransactionParty(event, TransactionParty.Type.CENTRAL_LEDGER,
                central.code(), central.name()));
        for (PostingLine line : lines) {
            records.persist(new LedgerEntry(id, line.account().id(), line.side(), line.amount(), timestamp));
        }
        records.persist(new CentralLedgerMovement(id, previousBalance, resultingBalance));
        records.flush();
        return new PostedInjection(id, reference, previousBalance, resultingBalance);
    }

    private static void applyEntries(List<PostingLine> lines, Instant timestamp) {
        try {
            for (PostingLine line : lines) {
                line.account().applyPosting(line.side(), line.amount(), timestamp);
            }
        } catch (IllegalArgumentException exception) {
            throw new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.CONFLICT,
                    "The financial position would exceed supported limits.");
        }
    }

    private static LedgerAccount requireAccount(List<LedgerAccount> accounts, String code, LedgerAccount.Type type) {
        return accounts.stream().filter(account -> account.code().equals(code) && account.canPost(type))
                .findFirst().orElseThrow(() -> new ApexBankException("FINANCIAL_OPERATION_FAILED",
                        HttpStatus.CONFLICT, "The required financial position is unavailable."));
    }

    private static Instant latest(Instant first, Instant second) {
        return first.isBefore(second) ? second : first;
    }

    record CapitalInjection(Money amount, String reason) {
        CapitalInjection {
            amount = Money.positive(amount.value());
            Objects.requireNonNull(reason);
            if (reason.isBlank() || reason.length() > 500) {
                throw new IllegalArgumentException("A valid posting reason is required");
            }
        }

        @Override
        public String toString() {
            return "CapitalInjection[REDACTED]";
        }
    }

    record PostedInjection(UUID transactionId, String reference, Money previousBalance, Money resultingBalance) {
    }
}

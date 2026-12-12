package com.apexbank.modules.finance.application.central;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition;
import com.apexbank.modules.finance.domain.ledger.CentralLedgerMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.LedgerEntry;
import com.apexbank.modules.finance.domain.ledger.PostingLine;
import com.apexbank.modules.finance.domain.transaction.AccountOpeningFunding;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionAccountEffect;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.modules.finance.infrastructure.persistence.LedgerAccountRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
class CentralLedgerPosting {
    private static final String ACCOUNT_OPENING_REASON = "Initial customer account funding";
    private static final String INSUFFICIENT_FUNDS = "INSUFFICIENT_CENTRAL_LEDGER_FUNDS";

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
        requireWritableTransaction();
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.SYSTEM_CAPITAL));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var capital = requireAccount(locked, LedgerAccount.SYSTEM_CAPITAL, LedgerAccount.Type.EQUITY);
        var lines = List.of(new PostingLine(central, EntrySide.DEBIT, instruction.amount()),
                new PostingLine(capital, EntrySide.CREDIT, instruction.amount()));
        var event = recordPosting(FinancialTransaction.Type.CENTRAL_FUND_INJECTION, instruction.amount(),
                instruction.reason(), central, lines, postingTime(locked, clock.instant()));
        records.flush();
        return new PostedInjection(event.id(), event.reference(), event.previousBalance(), event.resultingBalance());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    AllocateInitialBranchFunds.Allocation allocate(UUID branchId, String branchName, Money amount, Instant openedAt) {
        requireWritableTransaction();
        var openingAccount = LedgerAccount.openBranchFunds(branchId, openedAt);
        records.persist(openingAccount);
        records.persist(BranchFinancialPosition.open(openingAccount, openedAt));
        records.flush();

        String fundingCode = openingAccount.code();
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, fundingCode));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var branch = requireAccount(locked, fundingCode, LedgerAccount.Type.ASSET);
        if (central.balance().value().compareTo(amount.value()) < 0) {
            throw new ApexBankException("INSUFFICIENT_CENTRAL_LEDGER_FUNDS", HttpStatus.CONFLICT,
                    "Central Ledger funds are insufficient for the initial allocation.");
        }
        var lines = List.of(new PostingLine(central, EntrySide.CREDIT, amount),
                new PostingLine(branch, EntrySide.DEBIT, amount));
        var event = recordPosting(FinancialTransaction.Type.BRANCH_INITIAL_FUNDING, amount,
                "Initial branch funding", central, lines, postingTime(locked, clock.instant()));
        records.persist(new TransactionParty(event.transaction(), TransactionParty.Type.BRANCH,
                branchId.toString(), branchName));
        records.persist(new BranchFinancialMovement(event.id(), branchId,
                BranchFinancialMovement.PositionType.BRANCH_FUNDS, Money.ZERO, branch.balance()));
        records.flush();
        return new AllocateInitialBranchFunds.Allocation(event.id(), event.reference(), event.resultingBalance());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    FundAccountOpening.Outcome fundOpening(FundAccountOpening.Instruction instruction, FundAccountOpening.NewAccount newAccount) {
        requireWritableTransaction();
        UUID branchId = instruction.branchId();
        Money amount = instruction.amount();
        var position = records.find(BranchFinancialPosition.class, branchId, LockModeType.PESSIMISTIC_WRITE);
        if (position == null) {
            throw positionUnavailable();
        }
        String backingCode = LedgerAccount.depositBackingCode(branchId);
        String liabilityCode = LedgerAccount.depositLiabilityCode(branchId);
        var locked = accounts.lockAccounts(List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.ACCOUNT_OPENING_EXPENSE,
                backingCode, liabilityCode));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        Instant timestamp = postingTime(locked, latest(clock.instant(), position.depositUpdatedAt()));

        if (central.balance().value().compareTo(amount.value()) < 0) {
            var event = recordEvent(FinancialTransaction.Type.ACCOUNT_INITIAL_FUNDING, FinancialTransaction.Status.FAILED,
                    amount, ACCOUNT_OPENING_REASON, INSUFFICIENT_FUNDS, central, timestamp);
            recordOpeningContext(instruction, event, null);
            records.flush();
            return new FundAccountOpening.InsufficientFunds(event.id(), event.reference());
        }

        var expense = requireAccount(locked, LedgerAccount.ACCOUNT_OPENING_EXPENSE, LedgerAccount.Type.EXPENSE);
        Money previousDeposits = position.customerDepositPosition();
        var deposits = depositAccounts(locked, branchId, backingCode, liabilityCode, previousDeposits, timestamp);
        try {
            position.creditCustomerDeposits(amount, timestamp);
        } catch (IllegalArgumentException exception) {
            throw positionLimitExceeded();
        }

        var account = newAccount.openWithCredit(amount, timestamp);
        var lines = List.of(new PostingLine(central, EntrySide.CREDIT, amount),
                new PostingLine(deposits.backing(), EntrySide.DEBIT, amount),
                new PostingLine(expense, EntrySide.DEBIT, amount),
                new PostingLine(deposits.liability(), EntrySide.CREDIT, amount));
        var event = recordPosting(FinancialTransaction.Type.ACCOUNT_INITIAL_FUNDING, amount,
                ACCOUNT_OPENING_REASON, central, lines, timestamp);
        recordOpeningContext(instruction, event.transaction(), account.accountId());
        records.persist(new TransactionParty(event.transaction(), TransactionParty.Type.ACCOUNT,
                account.accountId().toString(), account.accountNumber()));
        records.persist(TransactionAccountEffect.openingCredit(event.id(), account.accountId(), amount));
        records.persist(new BranchFinancialMovement(event.id(), branchId,
                BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, previousDeposits,
                position.customerDepositPosition()));
        records.flush();
        return new FundAccountOpening.Funded(event.id(), event.reference(), account);
    }

    private DepositAccounts depositAccounts(List<LedgerAccount> locked, UUID branchId, String backingCode,
                                             String liabilityCode, Money deposits, Instant timestamp) {
        if (locked.size() == 2 && deposits.equals(Money.ZERO)) {
            // The branch position lock serializes first use. New rows are already exclusive to this transaction.
            var backing = LedgerAccount.openDepositBacking(branchId, timestamp);
            var liability = LedgerAccount.openDepositLiability(branchId, timestamp);
            records.persist(backing);
            records.persist(liability);
            return new DepositAccounts(backing, liability);
        }

        var backing = requireAccount(locked, backingCode, LedgerAccount.Type.ASSET);
        var liability = requireAccount(locked, liabilityCode, LedgerAccount.Type.LIABILITY);
        if (!backing.balance().equals(deposits) || !liability.balance().equals(deposits)) {
            throw positionUnavailable();
        }
        return new DepositAccounts(backing, liability);
    }

    private void recordOpeningContext(FundAccountOpening.Instruction instruction, FinancialTransaction event, UUID accountId) {
        records.persist(new AccountOpeningFunding(event.id(), accountId, instruction.customerId(), instruction.branchId()));
        records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH,
                instruction.branchId().toString(), instruction.branchName()));
    }

    private RecordedPosting recordPosting(FinancialTransaction.Type type, Money amount, String reason,
                                          LedgerAccount central, List<PostingLine> lines, Instant timestamp) {
        PostingLine.requireBalanced(lines);
        Money previousBalance = central.balance();
        applyEntries(lines, timestamp);
        var event = recordEvent(type, FinancialTransaction.Status.SUCCESS, amount, reason, null, central, timestamp);
        for (PostingLine line : lines) {
            records.persist(new LedgerEntry(event.id(), line.account().id(), line.side(), line.amount(), timestamp));
        }
        records.persist(new CentralLedgerMovement(event.id(), previousBalance, central.balance()));
        return new RecordedPosting(event, event.reference(), previousBalance, central.balance());
    }

    private FinancialTransaction recordEvent(FinancialTransaction.Type type, FinancialTransaction.Status status,
                                             Money amount, String reason, String failureReason,
                                             LedgerAccount central, Instant timestamp) {
        UUID id = UUID.randomUUID();
        var event = new FinancialTransaction(id, "FT-" + id, type, status, amount, timestamp, timestamp, reason, failureReason);
        records.persist(event);
        records.flush();
        records.persist(new TransactionParty(event, TransactionParty.Type.CENTRAL_LEDGER, central.code(), central.name()));
        return event;
    }

    private static Instant postingTime(List<LedgerAccount> locked, Instant earliest) {
        Instant time = earliest.truncatedTo(ChronoUnit.MICROS);
        for (LedgerAccount account : locked) {
            time = latest(time, account.updatedAt());
        }
        return time;
    }

    private static void requireWritableTransaction() {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Posting requires a writable transaction");
        }
    }

    private static void applyEntries(List<PostingLine> lines, Instant timestamp) {
        try {
            for (PostingLine line : lines) {
                line.account().applyPosting(line.side(), line.amount(), timestamp);
            }
        } catch (IllegalArgumentException exception) {
            throw positionLimitExceeded();
        }
    }

    private static LedgerAccount requireAccount(List<LedgerAccount> accounts, String code, LedgerAccount.Type type) {
        return accounts.stream().filter(account -> account.code().equals(code) && account.canPost(type))
                .findFirst().orElseThrow(CentralLedgerPosting::positionUnavailable);
    }

    private static ApexBankException positionUnavailable() {
        return new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.CONFLICT,
                "The required financial position is unavailable.");
    }

    private static ApexBankException positionLimitExceeded() {
        return new ApexBankException("FINANCIAL_OPERATION_FAILED", HttpStatus.CONFLICT,
                "The financial position would exceed supported limits.");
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

    private record DepositAccounts(LedgerAccount backing, LedgerAccount liability) {}

    private record RecordedPosting(FinancialTransaction transaction, String reference,
                                   Money previousBalance, Money resultingBalance) {
        UUID id() {
            return transaction.id();
        }
    }
}

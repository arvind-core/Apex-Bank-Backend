package com.apexbank.modules.finance.application.central;

import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.PostingLine;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionAccountEffect;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.finance.application.central.CentralLedgerPosting.*;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class LoanRepaymentPosting {
    private final CentralLedgerPosting journal;
    private final EntityManager records;
    private final Clock clock;

    /** The caller locks the source account and loan before entering finance. */
    public Event post(UUID loan, UUID branch, Source source, Method method, Components amounts, Consumer<Event> apply) {
        requireWritableTransaction();
        Money total = amounts.total();
        if (source.balance().value().compareTo(total.value()) < 0) {
            var failed = record(loan, source, method, amounts, clock.instant().truncatedTo(ChronoUnit.MICROS),
                    "INSUFFICIENT_FUNDS");
            apply.accept(failed);
            return failed;
        }
        var branches = List.of(source.branchId(), branch).stream().distinct()
                .sorted(Comparator.comparing(UUID::toString)).toList();
        var first = journal.lockPosition(branches.getFirst());
        var last = branches.size() == 1 ? first : journal.lockPosition(branches.getLast());
        var deposits = branches.getFirst().equals(source.branchId()) ? first : last;
        Money beforeDeposits = deposits.customerDepositPosition();
        if (beforeDeposits.value().compareTo(total.value()) < 0) {
            throw positionUnavailable();
        }
        var backing = LedgerAccount.depositBackingCode(source.branchId());
        var liability = LedgerAccount.depositLiabilityCode(source.branchId());
        var funds = LedgerAccount.branchFundsCode(branch);
        var codes = new ArrayList<>(List.of(backing, liability, funds, LedgerAccount.LOAN_RECEIVABLES));
        if (!Money.ZERO.equals(amounts.interest())) {
            codes.add(LedgerAccount.LOAN_INTEREST_INCOME);
        }
        if (!Money.ZERO.equals(amounts.charges())) {
            codes.add(LedgerAccount.FEE_INCOME);
        }
        var locked = journal.lockPositions(codes);
        Instant time = postingTime(locked, latest(clock.instant(), deposits.depositUpdatedAt()));
        var depositLedger = journal.depositAccounts(locked, source.branchId(), backing, liability, beforeDeposits, time);
        var funding = requireAccount(locked, funds, LedgerAccount.Type.ASSET);
        Money beforeFunds = funding.balance();
        var event = record(loan, source, method, amounts, time, null);
        apply.accept(event);
        deposits.debitCustomerDeposits(total, time);
        records.persist(TransactionAccountEffect.transfer(event.id(), source.accountId(), source.balance(), source.balance().subtract(total)));
        records.persist(new BranchFinancialMovement(event.id(), source.branchId(),
                BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, beforeDeposits, deposits.customerDepositPosition()));
        var lines = new ArrayList<>(List.of(
                new PostingLine(depositLedger.liability(), EntrySide.DEBIT, total),
                new PostingLine(depositLedger.backing(), EntrySide.CREDIT, total),
                new PostingLine(funding, EntrySide.DEBIT, total),
                new PostingLine(requireAccount(locked, LedgerAccount.LOAN_RECEIVABLES, LedgerAccount.Type.ASSET),
                        EntrySide.CREDIT, amounts.principal())));
        addIncome(locked, lines, LedgerAccount.LOAN_INTEREST_INCOME, amounts.interest());
        addIncome(locked, lines, LedgerAccount.FEE_INCOME, amounts.charges());
        journal.postJournal(event.transaction(), lines, time);
        records.persist(new BranchFinancialMovement(event.id(), branch,
                BranchFinancialMovement.PositionType.BRANCH_FUNDS, beforeFunds, funding.balance()));
        return event;
    }

    private Event record(UUID loan, Source source, Method method, Components amounts, Instant time, String failure) {
        var transaction = FinancialTransaction.loanPayment(method.name(), amounts.total(), amounts.charges(), time, failure);
        records.persist(transaction);
        records.flush();
        records.persist(new TransactionParty(transaction, TransactionParty.Type.LOAN, loan.toString(), loan.toString()));
        records.persist(new TransactionParty(transaction, TransactionParty.Type.ACCOUNT, source.accountId().toString(), source.number()));
        return new Event(transaction, time, failure == null);
    }

    private static void addIncome(List<LedgerAccount> accounts, List<PostingLine> lines, String code, Money amount) {
        if (!Money.ZERO.equals(amount)) {
            lines.add(new PostingLine(requireAccount(accounts, code, LedgerAccount.Type.INCOME), EntrySide.CREDIT, amount));
        }
    }

    public enum Method { LOAN_EMI_DUE, LOAN_EMI_ADVANCE, LOAN_EMI_AUTOMATIC, LOAN_EARLY_CLOSURE }

    public record Source(UUID accountId, UUID branchId, String number, Money balance) {
        @Override
        public String toString() {
            return "Source[REDACTED]";
        }
    }

    public record Components(Money principal, Money interest, Money charges) {
        public Components {
            Money.positive(principal.value());
            Money.nonnegative(interest.value());
            Money.nonnegative(charges.value());
        }

        public Money total() {
            return principal.add(interest).add(charges);
        }
    }

    public record Event(FinancialTransaction transaction, Instant time, boolean success) {
        public UUID id() {
            return transaction.id();
        }

        public String reference() {
            return transaction.reference();
        }
    }
}

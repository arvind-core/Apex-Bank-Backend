package com.apexbank.modules.finance.application.central;

import com.apexbank.modules.finance.domain.ledger.BranchFinancialMovement;
import com.apexbank.modules.finance.domain.ledger.BranchFinancialPosition;
import com.apexbank.modules.finance.domain.ledger.CentralLedgerMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.PostingLine;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
import com.apexbank.modules.finance.domain.transaction.TransactionAccountEffect;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.finance.application.central.CentralLedgerPosting.*;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class CreditCardSettlementPosting {
    private final CentralLedgerPosting journal;
    private final EntityManager records;
    private final Clock clock;

    public Event repay(Card card, UUID cycle, Source source, Money amount, boolean automatic, String remark,
                       String failure, ApplyEffects apply) {
        requireWritableTransaction();
        String method = automatic ? "CREDIT_CARD_AUTOMATIC_PAYMENT" : "CREDIT_CARD_MANUAL_PAYMENT";
        if (failure != null) {
            var event = paymentEvent(card, cycle, source, amount, method, remark, failure,
                    clock.instant().truncatedTo(ChronoUnit.MICROS));
            return event;
        }

        var branch = records.find(BranchFinancialPosition.class, source.branchId(), LockModeType.PESSIMISTIC_WRITE);
        if (branch == null || branch.customerDepositPosition().value().compareTo(amount.value()) < 0) {
            throw positionUnavailable();
        }
        String backing = LedgerAccount.depositBackingCode(source.branchId());
        String liability = LedgerAccount.depositLiabilityCode(source.branchId());
        var locked = journal.lockPositions(List.of(backing, liability, LedgerAccount.CREDIT_CARD_RECEIVABLES,
                LedgerAccount.CREDIT_CARD_REPAYMENT_BACKING));
        Instant now = postingTime(locked, latest(clock.instant(), branch.depositUpdatedAt()));
        Money before = branch.customerDepositPosition();
        var deposits = journal.depositAccounts(locked, source.branchId(), backing, liability, before, now);
        var event = paymentEvent(card, cycle, source, amount, method, remark, null, now);
        apply.apply(event);
        journal.decreaseCreditCardPaymentDeposits(branch, amount, now);
        records.persist(new BranchFinancialMovement(event.id(), source.branchId(),
                BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, before, branch.customerDepositPosition()));
        records.persist(TransactionAccountEffect.transfer(event.id(), source.accountId(), source.balance(), source.balance().subtract(amount)));
        journal.postJournal(event.transaction(), List.of(
                new PostingLine(deposits.liability(), EntrySide.DEBIT, amount),
                new PostingLine(deposits.backing(), EntrySide.CREDIT, amount),
                new PostingLine(requireAccount(locked, LedgerAccount.CREDIT_CARD_RECEIVABLES, LedgerAccount.Type.ASSET),
                        EntrySide.CREDIT, amount),
                new PostingLine(requireAccount(locked, LedgerAccount.CREDIT_CARD_REPAYMENT_BACKING, LedgerAccount.Type.ASSET),
                        EntrySide.DEBIT, amount)), now);
        return event;
    }

    public Event assess(Card card, UUID openCycle, Money interest, Money fee, ApplyEffects apply) {
        Money total = interest.add(fee);
        return post(card, openCycle, Type.CREDIT_CARD_ASSESSMENT, total, null, fee,
                List.of(new Line(LedgerAccount.CREDIT_CARD_RECEIVABLES, LedgerAccount.Type.ASSET, EntrySide.DEBIT, total),
                        new Line(LedgerAccount.INTEREST_INCOME, LedgerAccount.Type.INCOME, EntrySide.CREDIT, interest),
                        new Line(LedgerAccount.FEE_INCOME, LedgerAccount.Type.INCOME, EntrySide.CREDIT, fee)), apply);
    }

    public Event settleBalance(Card card, Source destination, Money amount, ApplyEffects apply) {
        requireWritableTransaction();
        var branch = records.find(BranchFinancialPosition.class, destination.branchId(), LockModeType.PESSIMISTIC_WRITE);
        if (branch == null) {
            throw positionUnavailable();
        }
        String backing = LedgerAccount.depositBackingCode(destination.branchId());
        String liability = LedgerAccount.depositLiabilityCode(destination.branchId());
        var locked = journal.lockPositions(List.of(backing, liability, LedgerAccount.CENTRAL_FUNDING,
                LedgerAccount.CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY));
        var central = requireAccount(locked, LedgerAccount.CENTRAL_FUNDING, LedgerAccount.Type.ASSET);
        var credit = requireAccount(locked, LedgerAccount.CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY, LedgerAccount.Type.LIABILITY);
        var funding = central.balance();
        if (funding.value().compareTo(amount.value()) < 0) {
            throw new ApexBankException("CREDIT_CARD_SETTLEMENT_BACKING_UNAVAILABLE", HttpStatus.CONFLICT,
                    "Settlement is temporarily unavailable. Your credit balance is intact.");
        }
        if (credit.balance().value().compareTo(amount.value()) < 0) {
            throw positionUnavailable();
        }
        var now = postingTime(locked, latest(clock.instant(), branch.depositUpdatedAt()));
        var previousDeposits = branch.customerDepositPosition();
        var deposits = journal.depositAccounts(locked, destination.branchId(), backing, liability, previousDeposits, now);
        Money resultingBalance;
        try {
            resultingBalance = destination.balance().add(amount);
            previousDeposits.add(amount);
        } catch (IllegalArgumentException overflow) {
            throw positionLimitExceeded();
        }
        var transaction = FinancialTransaction.creditCardSettlement(card.id(), card.customerId(), destination.accountId(), amount, now);
        recordCardEvent(card, transaction);
        var event = new Event(transaction, now);
        records.persist(new TransactionParty(transaction, TransactionParty.Type.ACCOUNT, destination.accountId().toString(), destination.number()));
        records.persist(new TransactionParty(transaction, TransactionParty.Type.CENTRAL_LEDGER, central.code(), central.name()));
        apply.apply(event);
        journal.increaseCreditCardSettlementDeposits(branch, amount, now);
        records.persist(TransactionAccountEffect.transfer(event.id(), destination.accountId(), destination.balance(), resultingBalance));
        records.persist(new BranchFinancialMovement(event.id(), destination.branchId(),
                BranchFinancialMovement.PositionType.CUSTOMER_DEPOSIT_POSITION, previousDeposits, branch.customerDepositPosition()));
        journal.postJournal(transaction, List.of(new PostingLine(credit, EntrySide.DEBIT, amount),
                new PostingLine(deposits.liability(), EntrySide.CREDIT, amount),
                new PostingLine(deposits.backing(), EntrySide.DEBIT, amount),
                new PostingLine(central, EntrySide.CREDIT, amount)), now);
        records.persist(new CentralLedgerMovement(event.id(), funding, central.balance()));
        return event;
    }

    public Event redeem(Card card, Money amount, Money debt, ApplyEffects apply) {
        return post(card, null, Type.CREDIT_CARD_REWARD_REDEEM, amount, debt, null,
                List.of(new Line(LedgerAccount.REWARDS_LIABILITY, LedgerAccount.Type.LIABILITY, EntrySide.DEBIT, amount),
                        new Line(LedgerAccount.CREDIT_CARD_RECEIVABLES, LedgerAccount.Type.ASSET, EntrySide.CREDIT, debt),
                        new Line(LedgerAccount.CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY, LedgerAccount.Type.LIABILITY,
                                EntrySide.CREDIT, amount.subtract(debt))), apply);
    }

    public Event expire(Card card, Money amount, ApplyEffects apply) {
        return post(card, null, Type.CREDIT_CARD_REWARD_EXPIRY, amount, null, null,
                List.of(new Line(LedgerAccount.REWARDS_LIABILITY, LedgerAccount.Type.LIABILITY, EntrySide.DEBIT, amount),
                        new Line(LedgerAccount.REWARDS_EXPENSE, LedgerAccount.Type.EXPENSE, EntrySide.CREDIT, amount)), apply);
    }

    private Event post(Card card, UUID cycle, Type type, Money amount, Money reduction, Money fee,
                       List<Line> instructions, ApplyEffects apply) {
        requireWritableTransaction();
        var active = instructions.stream().filter(line -> !line.amount().equals(Money.ZERO)).toList();
        var locked = journal.lockPositions(active.stream().map(Line::code).toList());
        Instant now = postingTime(locked, clock.instant());
        var transaction = FinancialTransaction.creditCardActivity(type, card.id(), card.customerId(), cycle,
                amount, reduction, fee, null, null, now, null, null);
        recordCardEvent(card, transaction);
        var event = new Event(transaction, now);
        apply.apply(event);
        var entries = new ArrayList<PostingLine>();
        for (var line : active) {
            entries.add(new PostingLine(requireAccount(locked, line.code(), line.type()), line.side(), line.amount()));
        }
        journal.postJournal(transaction, entries, now);
        return event;
    }

    private Event paymentEvent(Card card, UUID cycle, Source source, Money amount, String method,
                               String remark, String failure, Instant now) {
        var transaction = FinancialTransaction.creditCardActivity(Type.CREDIT_CARD_PAYMENT, card.id(), card.customerId(),
                cycle, amount, null, null, source.accountId(), method, now, remark, failure);
        recordCardEvent(card, transaction);
        records.persist(new TransactionParty(transaction, TransactionParty.Type.ACCOUNT, source.accountId().toString(), source.number()));
        return new Event(transaction, now);
    }

    private void recordCardEvent(Card card, FinancialTransaction transaction) {
        records.persist(transaction);
        records.flush();
        records.persist(new TransactionParty(transaction, TransactionParty.Type.CREDIT_CARD, card.id().toString(), card.masked()));
    }

    private record Line(String code, LedgerAccount.Type type, EntrySide side, Money amount) {}

    public record Card(UUID id, UUID customerId, String masked) {}
    public record Source(UUID accountId, UUID branchId, String number, Money balance) {}

    public record Event(FinancialTransaction transaction, Instant time) {
        public UUID id() {
            return transaction.id();
        }

        public String reference() {
            return transaction.reference();
        }
    }

    @FunctionalInterface
    public interface ApplyEffects {
        void apply(Event event);
    }
}

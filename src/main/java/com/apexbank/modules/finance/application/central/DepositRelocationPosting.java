package com.apexbank.modules.finance.application.central;

import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.finance.application.central.CentralLedgerPosting.latest;
import static com.apexbank.modules.finance.application.central.CentralLedgerPosting.postingTime;

@Service
@RequiredArgsConstructor
public class DepositRelocationPosting {
    private final CentralLedgerPosting journal;
    private final EntityManager records;
    private final JdbcClient jdbc;
    private final Clock clock;

    /** The account and both branch rows are locked by the caller until commit. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result post(Instruction instruction) {
        CentralLedgerPosting.requireWritableTransaction();
        UUID source = instruction.source().id();
        UUID destination = instruction.destination().id();
        var branchOrder = Stream.of(source, destination).sorted(Comparator.comparing(UUID::toString)).toList();
        var first = journal.lockPosition(branchOrder.getFirst());
        var second = journal.lockPosition(branchOrder.getLast());
        var sourcePosition = source.equals(branchOrder.getFirst()) ? first : second;
        var destinationPosition = source.equals(branchOrder.getFirst()) ? second : first;
        Money amount = instruction.amount();
        Money sourceBefore = sourcePosition.customerDepositPosition();
        Money destinationBefore = destinationPosition.customerDepositPosition();
        Money sourceAfter;
        Money destinationAfter;
        try {
            sourceAfter = Money.nonnegative(sourceBefore.subtract(amount).value());
            destinationAfter = destinationBefore.add(amount);
        } catch (IllegalArgumentException invalidPosition) {
            return new PositionConflict();
        }
        UUID id = UUID.randomUUID();
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (amount.equals(Money.ZERO)) {
            retain(id, null, instruction, now, sourceBefore, sourceAfter, destinationBefore, destinationAfter);
            return new Posted(id, null);
        }

        String sourceBacking = LedgerAccount.depositBackingCode(source);
        String sourceLiability = LedgerAccount.depositLiabilityCode(source);
        String destinationBacking = LedgerAccount.depositBackingCode(destination);
        String destinationLiability = LedgerAccount.depositLiabilityCode(destination);
        var locked = journal.lockPositions(List.of(sourceBacking, sourceLiability, destinationBacking, destinationLiability));
        Instant postedAt = postingTime(locked, latest(now, latest(sourcePosition.depositUpdatedAt(), destinationPosition.depositUpdatedAt())));
        var sourceLedger = journal.depositAccounts(locked, source, sourceBacking, sourceLiability, sourceBefore, postedAt);
        var destinationLedger = journal.depositAccounts(locked, destination, destinationBacking, destinationLiability, destinationBefore, postedAt);
        UUID eventId = UUID.randomUUID();
        var event = new FinancialTransaction(eventId, "FT-" + eventId, FinancialTransaction.Type.ACCOUNT_BRANCH_RELOCATION,
                FinancialTransaction.Status.SUCCESS, amount, postedAt, postedAt, null, null);
        records.persist(event);
        records.flush();
        retain(id, eventId, instruction, now, sourceBefore, sourceAfter, destinationBefore, destinationAfter);

        records.persist(new TransactionParty(event, TransactionParty.Type.ACCOUNT, instruction.accountId().toString(), instruction.number()));
        records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH, source.toString(), instruction.source().name()));
        records.persist(new TransactionParty(event, TransactionParty.Type.BRANCH, destination.toString(), instruction.destination().name()));
        journal.relocateDepositPositions(eventId, source, destination, sourcePosition, destinationPosition, amount, postedAt);
        journal.postJournal(event, CentralLedgerPosting.depositRelocationLines(sourceLedger, destinationLedger, amount), postedAt);
        records.flush();
        return new Posted(id, eventId);
    }

    /** The caller holds both branches and every live source account. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Consolidated consolidate(UUID operation, Branch source, Branch destination, Money deposits, List<UUID> accounts) {
        var result = journal.settleBranch(source.id(), source.name(), destination.id(), destination.name(),
                deposits, clock.instant());
        jdbc.sql("""
                INSERT INTO branch_decommission_settlement (operation_id, funds_event_id, deposits_event_id,
                    funds, deposits, central_before, central_after, destination_before, destination_after,
                    loan_receivables, account_count, settled_at)
                VALUES (:id, :fundsEvent, :depositEvent, :funds, :deposits, :centralBefore, :centralAfter,
                    :destinationBefore, :destinationAfter, :receivables, :count, :time)
                """).param("id", operation).param("fundsEvent", result.fundsEvent()).param("depositEvent", result.depositsEvent())
                .param("funds", result.funds().value()).param("deposits", result.deposits().value())
                .param("centralBefore", result.centralBefore().value()).param("centralAfter", result.centralAfter().value())
                .param("destinationBefore", result.destinationBefore().value()).param("destinationAfter", result.destinationAfter().value())
                .param("receivables", result.receivables().value()).param("count", accounts.size())
                .param("time", result.at().atOffset(ZoneOffset.UTC)).update();
        if (!accounts.isEmpty()) {
            int retained = jdbc.sql("""
                    INSERT INTO branch_decommission_account (operation_id, account_id, customer_id, balance,
                        status, previous_routing_revision)
                    SELECT :operation, id, customer_id, balance, status, branch_routing_revision
                    FROM account WHERE id IN (:accounts) AND branch_id = :source AND status <> 'CLOSED'
                    """).param("operation", operation).param("accounts", accounts).param("source", source.id()).update();
            if (retained != accounts.size()) {
                throw CentralLedgerPosting.positionUnavailable();
            }
        }
        return new Consolidated(result.fundsEvent(), result.depositsEvent(), result.at(), accounts.size());
    }

    private void retain(UUID id, UUID event, Instruction instruction, Instant at, Money sourceBefore, Money sourceAfter,
                        Money destinationBefore, Money destinationAfter) {
        jdbc.sql("""
                INSERT INTO account_branch_relocation (id, request_id, financial_transaction_id, account_id, customer_id,
                    source_branch_id, destination_branch_id, moved_at, amount, source_before, source_after,
                    destination_before, destination_after)
                VALUES (:id, :request, :event, :account, :owner, :source, :destination, :time, :amount,
                    :sourceBefore, :sourceAfter, :destinationBefore, :destinationAfter)
                """).param("id", id).param("request", instruction.requestId()).param("event", event)
                .param("account", instruction.accountId()).param("owner", instruction.customerId())
                .param("source", instruction.source().id()).param("destination", instruction.destination().id())
                .param("time", at.atOffset(ZoneOffset.UTC)).param("amount", instruction.amount().value())
                .param("sourceBefore", sourceBefore.value()).param("sourceAfter", sourceAfter.value())
                .param("destinationBefore", destinationBefore.value()).param("destinationAfter", destinationAfter.value()).update();
    }

    public record Branch(UUID id, String name) {}

    public record Instruction(UUID requestId, UUID accountId, UUID customerId, String number, Branch source,
                              Branch destination, Money amount) {
        public Instruction {
            amount = Money.nonnegative(amount.value());
            if (source.id().equals(destination.id())) {
                throw new IllegalArgumentException("Distinct source and destination branches are required");
            }
        }
        @Override public String toString() {
            return "DepositRelocationInstruction[REDACTED]";
        }
    }

    public record Consolidated(UUID fundsEventId, UUID depositsEventId, Instant settledAt, int accountCount) {}

    public sealed interface Result permits Posted, PositionConflict {}
    public record Posted(UUID relocationId, UUID eventId) implements Result {}
    public record PositionConflict() implements Result {}
}

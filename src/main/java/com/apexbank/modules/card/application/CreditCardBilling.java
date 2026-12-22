package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.domain.CreditCardCycleAllocation;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.finance.application.central.CreditCardSettlementPosting;
import com.apexbank.modules.trustscore.application.scoring.RecordStatementTrustScore;
import com.apexbank.modules.trustscore.domain.score.StatementOutcome;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CreditCardBilling {
    private static final int MAX_ELAPSED_CYCLES = 12;
    private final CreditCards cards;
    private final DebitCardConfiguration configuration;
    private final CreditCardSettlementPosting posting;
    private final RecordStatementTrustScore scoring;
    private final AuditRecorder audit;
    private final EntityManager records;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, UUID card, LocalDate from, LocalDate to, int page, int size) {
        cards.read(actor, card);
        if (page < 0 || size < 1 || size > 100 || page > Integer.MAX_VALUE / size || from != null && to != null && from.isAfter(to)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid billing history filters.");
        }
        String scope = " from CreditCardBillingCycle c where c.creditCardId = :card"
                + (from == null ? "" : " and c.cycleEndDate >= :from")
                + (to == null ? "" : " and c.cycleEndDate <= :to");
        var count = records.createQuery("select count(c)" + scope, Long.class).setParameter("card", card);
        var read = records.createQuery(scope + " order by c.cycleEndDate desc, c.id desc", CreditCardBillingCycle.class)
                .setParameter("card", card).setFirstResult(page * size).setMaxResults(size);
        if (from != null) {
            count.setParameter("from", from);
            read.setParameter("from", from);
        }
        if (to != null) {
            count.setParameter("to", to);
            read.setParameter("to", to);
        }
        return new Page(read.getResultList().stream().map(CreditCardBilling::statement).toList(), page, size, count.getSingleResult());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Statement get(AuthenticatedIdentity actor, UUID card, UUID cycle) {
        cards.read(actor, card);
        var found = records.find(CreditCardBillingCycle.class, cycle);
        if (found == null || !found.getCreditCardId().equals(card)) {
            throw new ApexBankException("CREDIT_CARD_BILLING_CYCLE_NOT_FOUND", HttpStatus.NOT_FOUND, "Billing cycle not found.");
        }
        return statement(found);
    }

    @Transactional
    public boolean closeElapsed(UUID cardId) {
        var card = records.find(CreditCard.class, cardId, LockModeType.PESSIMISTIC_WRITE);
        if (card == null || card.getStatus() == CreditCard.Status.CLOSED) {
            return true;
        }
        var now = cards.now();
        return rollForward(card, now).acceptsPurchases(now);
    }

    CreditCardBillingCycle ensureCurrentOpen(CreditCard card, Instant now) {
        var cycle = rollForward(card, now);
        if (!cycle.acceptsPurchases(now)) {
            throw CreditCards.conflict("CREDIT_CARD_BILLING_UNAVAILABLE", "The credit card billing cycle is still being reconciled.");
        }
        return cycle;
    }

    private CreditCardBillingCycle rollForward(CreditCard card, Instant now) {
        var cycle = lockOpen(card.getId());
        if (cycle == null) {
            throw CreditCards.conflict("CREDIT_CARD_BILLING_UNAVAILABLE", "The credit card has no open billing cycle.");
        }
        var today = LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE);
        for (int closed = 0; closed < MAX_ELAPSED_CYCLES && !today.isBefore(cycle.getCycleEndDate()); closed++) {
            var boundary = cycle.getCycleEndDate().atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
            var policy = configuration.creditBillingAt(boundary);
            cycle.bill(now);
            audit.recordSystemEvent("CREDIT_CARD_STATEMENT_BILLED", "CREDIT_CARD_BILLING_CYCLE", cycle.getId().toString(),
                    AuditState.status("OPEN"), AuditState.status(cycle.getStatus().name()), null);
            records.flush();
            cycle = cycle.openNext(policy, new Money(card.getOutstandingAmount()), now);
            records.persist(cycle);
            records.flush();
        }
        return cycle;
    }

    CreditCardBillingCycle lockOpen(UUID cardId) {
        return records.createQuery("from CreditCardBillingCycle c where c.creditCardId = :card and c.status = OPEN",
                        CreditCardBillingCycle.class).setParameter("card", cardId).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getSingleResultOrNull();
    }

    List<CreditCardBillingCycle> lockCollectible(UUID card, boolean includeOpen) {
        return records.createQuery("""
                from CreditCardBillingCycle c where c.creditCardId = :card and (c.billedAt is not null or :open = true and c.status = OPEN)
                    and (c.remainingPrincipal > 0 or c.remainingCharges > 0)
                order by c.cycleEndDate, c.id
                """, CreditCardBillingCycle.class).setParameter("card", card).setParameter("open", includeOpen)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
    }

    boolean hasUnsettledObligations(UUID card, Instant now) {
        LocalDate today = LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE);
        return records.createQuery("""
                select count(c) from CreditCardBillingCycle c where c.creditCardId = :card
                    and (c.remainingPrincipal > 0 or c.remainingCharges > 0
                        or (c.billedAt is not null and c.dueDate < :today and c.assessedAt is null and c.closingOutstanding > 0))
                """, Long.class).setParameter("card", card).setParameter("today", today).getSingleResult() != 0;
    }

    List<Allocation> allocate(List<CreditCardBillingCycle> cycles, Money amount, UUID event, Instant now) {
        var remainder = amount;
        var allocations = new ArrayList<Allocation>();
        for (var cycle : cycles) {
            if (remainder.equals(Money.ZERO)) {
                break;
            }
            Money applied = new Money(remainder.value().min(cycle.collectible().value()));
            var reduction = cycle.reduce(applied);
            records.persist(new CreditCardCycleAllocation(event, cycle, reduction, now));
            allocations.add(new Allocation(cycle.getId(), applied.value()));
            remainder = remainder.subtract(applied);
        }
        if (!remainder.equals(Money.ZERO)) {
            throw new IllegalStateException("Credit card allocated amount does not reconcile");
        }
        return allocations;
    }

    @Transactional
    public void assess(UUID cardId, UUID cycleId) {
        var card = records.find(CreditCard.class, cardId, LockModeType.PESSIMISTIC_WRITE);
        if (card == null || card.getStatus() == CreditCard.Status.CLOSED) {
            return;
        }
        var cycle = records.find(CreditCardBillingCycle.class, cycleId, LockModeType.PESSIMISTIC_WRITE);
        var now = cards.now();
        if (cycle == null || !cardId.equals(cycle.getCreditCardId()) || cycle.getBilledAt() == null
                || cycle.getAssessedAt() != null || now.isBefore(cycle.cutoff())) {
            return;
        }
        var open = ensureCurrentOpen(card, now);
        var afterCutoff = allocationsAtOrAfterCutoff(cycle);
        var previous = cycle.getStatus();
        var assessment = cycle.calculateAssessment(configuration.creditBillingAt(cycle.cutoff()),
                afterCutoff.total(), afterCutoff.principal(), now);
        var interest = new Money(assessment.interest());
        var fee = new Money(assessment.lateFee());
        if (interest.add(fee).equals(Money.ZERO)) {
            cycle.recordAssessment(assessment, null, now);
        } else {
            posting.assess(financeCard(card), open.getId(), interest, fee, event -> {
                cycle.recordAssessment(assessment, event.id(), now);
                card.applyAssessment(interest.add(fee), event.time());
                open.postAssessment(interest, fee);
            });
        }
        if (cycle.getClosingOutstanding().signum() > 0) {
            StatementOutcome outcome;
            if (assessment.paidAtCutoff().compareTo(cycle.getClosingOutstanding()) >= 0) {
                outcome = StatementOutcome.STATEMENT_PAID_IN_FULL;
            } else if (assessment.missedMinimum()) {
                outcome = StatementOutcome.STATEMENT_MINIMUM_MISSED;
            } else {
                outcome = StatementOutcome.STATEMENT_MINIMUM_MET;
            }
            scoring.record(card.getCustomerId(), cycleId, outcome, cycle.cutoff());
        }
        var before = AuditState.status(previous.name());
        var after = AuditState.status(cycle.getStatus().name());
        if (assessment.missedMinimum()) {
            audit.recordSystemOutcome("CREDIT_CARD_MINIMUM_DUE_MISSED", "CREDIT_CARD_BILLING_CYCLE", cycleId.toString(),
                    before, after, null, AuditCommunication.customer(NotificationType.CARD_PAYMENT_OVERDUE, card.getCustomerId(), cycleId));
        } else {
            audit.recordSystemEvent("CREDIT_CARD_DUE_ASSESSED", "CREDIT_CARD_BILLING_CYCLE", cycleId.toString(), before, after, null);
        }
    }

    void retainClosedStatementChecks(CreditCard card, Instant closedAt) {
        // The card lock serializes this handoff with billing, payments and reward allocations.
        records.createQuery("""
                update CreditCardBillingCycle c set c.closedScorePending = true
                where c.creditCardId = :card and c.status = PAID
                    and c.billedAt is not null and c.assessedAt is null and c.closingOutstanding > 0
                    and c.paidAmount = c.closingOutstanding and c.dueDate >= :today
                """).setParameter("card", card.getId())
                .setParameter("today", LocalDate.ofInstant(closedAt, CreditCardBillingCycle.BUSINESS_ZONE))
                .executeUpdate();
    }

    @Transactional
    public void scoreClosedStatement(UUID cardId, UUID cycleId) {
        var card = records.find(CreditCard.class, cardId, LockModeType.PESSIMISTIC_WRITE);
        if (card == null || card.getStatus() != CreditCard.Status.CLOSED) {
            return;
        }
        var cycle = records.find(CreditCardBillingCycle.class, cycleId, LockModeType.PESSIMISTIC_WRITE);
        if (cycle == null || !cardId.equals(cycle.getCreditCardId()) || !cycle.isClosedScorePending()
                || cards.now().isBefore(cycle.cutoff())) {
            return;
        }
        var paid = cycle.paidBeforeCutoff(allocationsAtOrAfterCutoff(cycle).total());
        if (paid.compareTo(cycle.getClosingOutstanding()) < 0) {
            throw new IllegalStateException("Closed-card statement was not fully settled by the cutoff");
        }
        scoring.record(card.getCustomerId(), cycleId, StatementOutcome.STATEMENT_PAID_IN_FULL, cycle.cutoff());
        cycle.completeClosedScoreCheck();
    }

    private CutoffAllocations allocationsAtOrAfterCutoff(CreditCardBillingCycle cycle) {
        Object[] late = records.createQuery("""
                select coalesce(sum(a.principalAmount + a.chargeAmount), 0), coalesce(sum(a.principalAmount), 0)
                from CreditCardCycleAllocation a where a.creditCardBillingCycleId = :cycle and a.allocatedAt >= :cutoff
                """, Object[].class).setParameter("cycle", cycle.getId()).setParameter("cutoff", cycle.cutoff()).getSingleResult();
        return new CutoffAllocations((BigDecimal) late[0], (BigDecimal) late[1]);
    }

    private record CutoffAllocations(BigDecimal total, BigDecimal principal) {}

    static CreditCardSettlementPosting.Card financeCard(CreditCard card) {
        return new CreditCardSettlementPosting.Card(card.getId(), card.getCustomerId(), "************" + card.getLastFour());
    }

    private static Statement statement(CreditCardBillingCycle cycle) {
        return new Statement(cycle.getId(), cycle.getCycleStartDate(), cycle.getCycleEndDate(), cycle.getDueDate(),
                cycle.getStatus().name(), cycle.getOpeningOutstanding(), cycle.getSpending(), cycle.getClosingOutstanding(),
                cycle.getMinimumDue(), cycle.getPaidAmount(), cycle.collectible().value(), cycle.getInterestAmount(), cycle.getFeeAmount(),
                cycle.getAutomaticPaymentAttemptedAt(), cycle.getAutomaticPaymentOutcome(), cycle.getAssessedAt(),
                cycle.getMinimumDueMissed(), cycle.getAssessedInterest(), cycle.getAssessedLateFee());
    }

    public record Allocation(UUID billingCycleId, BigDecimal amount) {}
    public record Statement(UUID cycleId, LocalDate cycleStartDate, LocalDate cycleEndDate, LocalDate dueDate, String status,
                            BigDecimal openingOutstanding, BigDecimal spending, BigDecimal statementAmount, BigDecimal minimumDue,
                            BigDecimal paidAmount, BigDecimal remainingAmount, BigDecimal interest, BigDecimal fees,
                            Instant automaticPaymentAttemptedAt, CreditCardBillingCycle.AutomaticPaymentOutcome automaticPaymentOutcome,
                            Instant assessedAt, Boolean minimumDueMissed, BigDecimal assessedInterest, BigDecimal assessedLateFee) {}
    public record Page(List<Statement> items, int page, int pageSize, long totalElements) {
        @JsonProperty
        public long totalPages() {
            return Math.ceilDiv(totalElements, pageSize);
        }
    }
}

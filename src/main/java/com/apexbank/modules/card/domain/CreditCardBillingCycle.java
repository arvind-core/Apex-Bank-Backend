package com.apexbank.modules.card.domain;

import com.apexbank.modules.configuration.domain.CreditCardPolicy.Billing;
import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@Table(name = "credit_card_billing_cycle")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CreditCardBillingCycle {
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");

    public enum Status { OPEN, BILLED, PARTIAL, PAID, OVERDUE, CLOSED }

    @Id
    private UUID id;
    @Column(nullable = false, updatable = false)
    private UUID creditCardId;
    @Column(nullable = false, updatable = false)
    private LocalDate cycleStartDate;
    @Column(nullable = false, updatable = false)
    private LocalDate cycleEndDate;
    @Column(nullable = false, updatable = false)
    private LocalDate dueDate;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal openingOutstanding;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal spending;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal closingOutstanding;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal minimumDue;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal paidAmount;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal interestAmount;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal feeAmount;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal remainingPrincipal;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal remainingCharges;
    private BigDecimal minimumDuePercentage;
    private Instant automaticPaymentAttemptedAt;
    @Enumerated(EnumType.STRING)
    private AutomaticPaymentOutcome automaticPaymentOutcome;
    private Instant assessedAt;
    private Boolean minimumDueMissed;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal paidAtCutoff;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal principalAtCutoff;
    private BigDecimal appliedInterestRate;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal configuredLateFee;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal assessedInterest;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal assessedLateFee;
    private UUID assessmentTransactionId;
    private Instant billedAt;
    private boolean closedScorePending;
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    public enum AutomaticPaymentOutcome {
        PAID, ALREADY_PAID, NO_PAYMENT_ACCOUNT, INVALID_PAYMENT_ACCOUNT, INSUFFICIENT_FUNDS, MISSED_WINDOW
    }

    public static CreditCardBillingCycle open(UUID cardId, LocalDate start, Billing policy, Money opening, Instant now) {
        var month = YearMonth.from(start);
        var date = statementDate(month, policy.statementDay());
        return create(cardId, start, date.isAfter(start) ? date : statementDate(month.plusMonths(1), policy.statementDay()),
                policy, opening, now);
    }

    public CreditCardBillingCycle openNext(Billing policy, Money opening, Instant now) {
        if (billedAt == null) {
            throw new IllegalStateException("Close the current statement before creating the next cycle");
        }
        return create(creditCardId, cycleEndDate, statementDate(YearMonth.from(cycleEndDate).plusMonths(1), policy.statementDay()),
                policy, opening, now);
    }

    private static CreditCardBillingCycle create(UUID cardId, LocalDate start, LocalDate statementDate,
                                                 Billing policy, Money opening, Instant now) {
        var cycle = new CreditCardBillingCycle();
        cycle.id = UUID.randomUUID();
        cycle.creditCardId = cardId;
        cycle.cycleStartDate = start;
        cycle.cycleEndDate = statementDate;
        cycle.minimumDuePercentage = policy.minimumDuePercentage();
        cycle.dueDate = cycle.cycleEndDate.plusDays(policy.dueDateOffsetDays());
        cycle.status = Status.OPEN;
        cycle.openingOutstanding = Money.nonnegative(opening.value()).value();
        cycle.spending = Money.ZERO.value();
        cycle.paidAmount = Money.ZERO.value();
        cycle.interestAmount = Money.ZERO.value();
        cycle.feeAmount = Money.ZERO.value();
        cycle.remainingPrincipal = Money.ZERO.value();
        cycle.remainingCharges = Money.ZERO.value();
        cycle.createdAt = now;
        return cycle;
    }

    public boolean acceptsPurchases(Instant now) {
        var date = now.atZone(BUSINESS_ZONE).toLocalDate();
        return status == Status.OPEN && !date.isBefore(cycleStartDate) && date.isBefore(cycleEndDate);
    }

    public void postPurchase(Money amount, Money fee, Money creditApplied, Instant now) {
        Money total = amount.add(fee);
        Money principal = Money.nonnegative(total.subtract(creditApplied).value());
        if (!acceptsPurchases(now)) {
            throw new IllegalStateException("Purchases require the current open billing cycle");
        }
        spending = new Money(spending.add(total.value())).value();
        remainingPrincipal = new Money(remainingPrincipal.add(principal.value())).value();
    }

    public void bill(Instant now) {
        if (status != Status.OPEN || now.isBefore(cycleEndDate.atStartOfDay(BUSINESS_ZONE).toInstant())) {
            throw new IllegalStateException("Only an elapsed open cycle can be billed");
        }
        closingOutstanding = new Money(remainingPrincipal.add(remainingCharges)).value();
        minimumDue = percentageOf(closingOutstanding, minimumDuePercentage).min(closingOutstanding);
        status = closingOutstanding.signum() == 0 ? Status.PAID : Status.BILLED;
        billedAt = now;
    }

    public Money collectible() {
        return new Money(remainingPrincipal.add(remainingCharges));
    }

    public Reduction reduce(Money amount) {
        if (amount.value().compareTo(collectible().value()) > 0 || amount.value().signum() <= 0) {
            throw new IllegalArgumentException("Invalid billing cycle allocation");
        }
        var principal = remainingPrincipal.min(amount.value());
        var charges = amount.value().subtract(principal);
        remainingPrincipal = remainingPrincipal.subtract(principal);
        remainingCharges = remainingCharges.subtract(charges);
        if (billedAt != null) {
            paidAmount = paidAmount.add(amount.value());
            updateBilledStatus();
        }
        return new Reduction(principal, charges);
    }

    public void postAssessment(Money interest, Money fee) {
        if (status != Status.OPEN) {
            throw new IllegalStateException("Assessment charges require the open cycle");
        }
        interestAmount = new Money(interestAmount.add(interest.value())).value();
        feeAmount = new Money(feeAmount.add(fee.value())).value();
        remainingCharges = new Money(remainingCharges.add(interest.value()).add(fee.value())).value();
    }

    public Instant cutoff() {
        return dueDate.plusDays(1).atStartOfDay(BUSINESS_ZONE).toInstant();
    }

    public Assessment calculateAssessment(Billing policy, BigDecimal paidAfterCutoff, BigDecimal principalPaidAfterCutoff, Instant now) {
        requireAssessmentDue(now);
        var paid = paidBeforeCutoff(paidAfterCutoff);
        var principal = Money.nonnegative(remainingPrincipal.add(principalPaidAfterCutoff)).value();
        boolean missedMinimum = paid.compareTo(minimumDue) < 0;
        var interest = percentageOf(principal, policy.monthlyInterestRate());
        return new Assessment(paid, principal, missedMinimum, policy.monthlyInterestRate(), policy.lateFee(),
                interest, missedMinimum ? policy.lateFee() : Money.ZERO.value());
    }

    public BigDecimal paidBeforeCutoff(BigDecimal paidAfterCutoff) {
        return Money.nonnegative(paidAmount.subtract(paidAfterCutoff)).value();
    }

    public void completeClosedScoreCheck() {
        closedScorePending = false;
    }

    public void recordAssessment(Assessment assessment, UUID postingId, Instant now) {
        requireAssessmentDue(now);
        if ((postingId == null) != (assessment.interest().add(assessment.lateFee()).signum() == 0)) {
            throw new IllegalArgumentException("An assessment requires a posting exactly when it creates charges");
        }
        paidAtCutoff = assessment.paidAtCutoff();
        principalAtCutoff = assessment.principalAtCutoff();
        minimumDueMissed = assessment.missedMinimum();
        assessedAt = now;
        appliedInterestRate = assessment.interestRate();
        configuredLateFee = assessment.configuredLateFee();
        assessedInterest = assessment.interest();
        assessedLateFee = assessment.lateFee();
        assessmentTransactionId = postingId;
        updateBilledStatus();
    }

    private void requireAssessmentDue(Instant now) {
        if (billedAt == null || assessedAt != null || now.isBefore(cutoff())) {
            throw new IllegalStateException("Statement is not due for assessment");
        }
    }

    public void recordAutomaticPayment(AutomaticPaymentOutcome outcome, Instant now) {
        if (automaticPaymentAttemptedAt != null || billedAt == null
                || now.isBefore(dueDate.atStartOfDay(BUSINESS_ZONE).toInstant())) {
            throw new IllegalStateException("Statement is not eligible for an automatic payment attempt");
        }
        automaticPaymentAttemptedAt = now;
        automaticPaymentOutcome = outcome;
    }

    public void close() {
        if (status != Status.OPEN || !collectible().equals(Money.ZERO)) {
            throw new IllegalStateException("Only an empty open cycle can be retired");
        }
        status = Status.CLOSED;
    }

    private void updateBilledStatus() {
        if (collectible().equals(Money.ZERO)) {
            status = Status.PAID;
        } else if (Boolean.TRUE.equals(minimumDueMissed)) {
            status = Status.OVERDUE;
        } else if (paidAmount.signum() > 0) {
            status = Status.PARTIAL;
        } else {
            status = Status.BILLED;
        }
    }

    private static LocalDate statementDate(YearMonth month, int statementDay) {
        return month.atDay(Math.min(statementDay, month.lengthOfMonth()));
    }

    private static BigDecimal percentageOf(BigDecimal amount, BigDecimal percentage) {
        return amount.multiply(percentage).movePointLeft(2).setScale(2, RoundingMode.HALF_UP);
    }

    public record Reduction(BigDecimal principal, BigDecimal charges) {}

    public record Assessment(BigDecimal paidAtCutoff, BigDecimal principalAtCutoff, boolean missedMinimum,
                             BigDecimal interestRate, BigDecimal configuredLateFee, BigDecimal interest, BigDecimal lateFee) {}
}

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
    private Instant billedAt;
    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    public static CreditCardBillingCycle open(UUID cardId, LocalDate start, Billing policy, Money opening, Instant now) {
        var cycle = new CreditCardBillingCycle();
        cycle.id = UUID.randomUUID();
        cycle.creditCardId = cardId;
        cycle.cycleStartDate = start;
        var month = YearMonth.from(start);
        LocalDate statementDate = statementDate(month, policy.statementDay());
        cycle.cycleEndDate = statementDate.isAfter(start) ? statementDate : statementDate(month.plusMonths(1), policy.statementDay());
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

    public void bill(Billing policy, Instant now) {
        if (status != Status.OPEN || now.isBefore(cycleEndDate.atStartOfDay(BUSINESS_ZONE).toInstant())) {
            throw new IllegalStateException("Only an elapsed open cycle can be billed");
        }
        closingOutstanding = new Money(remainingPrincipal.add(remainingCharges)).value();
        minimumDue = percentageOf(closingOutstanding, policy.minimumDuePercentage()).min(closingOutstanding);
        status = closingOutstanding.signum() == 0 ? Status.PAID : Status.BILLED;
        billedAt = now;
    }

    public Assessment assessAtCutoff(Billing policy) {
        if (billedAt == null) {
            throw new IllegalStateException("Only billed cycles can be assessed");
        }
        boolean missedMinimum = paidAmount.compareTo(minimumDue) < 0;
        var interest = percentageOf(remainingPrincipal, policy.monthlyInterestRate());
        return new Assessment(missedMinimum, interest, missedMinimum ? policy.lateFee() : Money.ZERO.value());
    }

    private static LocalDate statementDate(YearMonth month, int statementDay) {
        return month.atDay(Math.min(statementDay, month.lengthOfMonth()));
    }

    private static BigDecimal percentageOf(BigDecimal amount, BigDecimal percentage) {
        return amount.multiply(percentage).movePointLeft(2).setScale(2, RoundingMode.HALF_UP);
    }

    public record Assessment(boolean missedMinimum, BigDecimal interest, BigDecimal lateFee) {}
}

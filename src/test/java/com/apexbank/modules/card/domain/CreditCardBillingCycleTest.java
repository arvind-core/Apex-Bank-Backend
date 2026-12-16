package com.apexbank.modules.card.domain;

import com.apexbank.modules.configuration.domain.CreditCardPolicy.Billing;
import com.apexbank.shared.money.Money;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CreditCardBillingCycleTest {
    private static final Billing V1 = new Billing(31, 15, null, null, null);

    @Test
    void clampsLeapFebruaryAndAppliesFutureDatesOnlyToTheNextCycle() {
        var cycle = open("2028-02-02", V1, Money.ZERO);
        assertThat(cycle.getCycleEndDate()).isEqualTo("2028-02-29");
        assertThat(cycle.getDueDate()).isEqualTo("2028-03-15");
        Instant statement = Instant.parse("2028-02-28T18:30:00Z");
        assertThat(cycle.acceptsPurchases(statement.minusSeconds(1))).isTrue();
        assertThat(cycle.acceptsPurchases(statement)).isFalse();
        cycle.bill(statement);
        var next = cycle.openNext(new Billing(12, 7, BigDecimal.TEN, null, null), Money.ZERO, statement);
        assertThat(next.getCycleEndDate()).isEqualTo("2028-03-12");
        assertThat(next.getDueDate()).isEqualTo("2028-03-19");
        assertThat(cycle.getDueDate()).isEqualTo("2028-03-15");
    }

    @Test
    void startsNextCalendarMonthWhenIssuedOnStatementDayAndCrossesYearBoundary() {
        assertThat(open("2027-12-31", V1, Money.ZERO).getCycleEndDate()).isEqualTo("2028-01-31");
        assertThat(open("2027-02-02", V1, Money.ZERO).getCycleEndDate()).isEqualTo("2027-02-28");
    }

    @Test
    void minimumDueRoundsHalfUpAndCarriedDebtDoesNotCreateAnotherObligation() {
        var cycle = open("2028-02-02", V1, money("90"));
        cycle.postPurchase(money("10.10"), Money.ZERO, Money.ZERO, at("2028-02-10"));
        cycle.bill(at("2028-02-29"));
        assertThat(cycle.getOpeningOutstanding()).isEqualByComparingTo("90");
        assertThat(cycle.getClosingOutstanding()).isEqualByComparingTo("10.10");
        assertThat(cycle.getMinimumDue()).isEqualByComparingTo("0.51");
        cycle.reduce(money("0.51"));
        var assessed = cycle.calculateAssessment(V1, BigDecimal.ZERO, BigDecimal.ZERO, cycle.cutoff());
        assertThat(assessed.missedMinimum()).isFalse();
        assertThat(assessed.interest()).isEqualByComparingTo("0.29");
        assertThat(assessed.lateFee()).isEqualByComparingTo("0");
        assertThat(cycle.getAssessedAt()).isNull();
        assertThatThrownBy(() -> cycle.recordAssessment(assessed, null, cycle.cutoff()))
                .isInstanceOf(IllegalArgumentException.class);
        var postingId = UUID.randomUUID();
        cycle.recordAssessment(assessed, postingId, cycle.cutoff());
        assertThat(cycle.getAssessmentTransactionId()).isEqualTo(postingId);
        assertThatThrownBy(() -> cycle.calculateAssessment(V1, BigDecimal.ZERO, BigDecimal.ZERO, cycle.cutoff()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reconstructsCutoffExcludesChargesFromPrincipalAndIgnoresFuturePaymentsForMinimumDue() {
        var cycle = open("2028-02-02", V1, Money.ZERO);
        cycle.postPurchase(money("10"), Money.ZERO, Money.ZERO, at("2028-02-10"));
        cycle.postAssessment(money("5"), money("2"));
        cycle.bill(at("2028-02-29"));
        cycle.reduce(money("3"));
        var assessed = cycle.calculateAssessment(V1, new BigDecimal("3"), new BigDecimal("3"), cycle.cutoff().plusSeconds(30));
        assertThat(assessed.missedMinimum()).isTrue();
        assertThat(assessed.interest()).isEqualByComparingTo("0.30");
        assertThat(assessed.lateFee()).isEqualByComparingTo("500");
        cycle.recordAssessment(assessed, UUID.randomUUID(), cycle.cutoff().plusSeconds(30));
        assertThat(cycle.getPrincipalAtCutoff()).isEqualByComparingTo("10");
        assertThat(cycle.getStatus()).isEqualTo(CreditCardBillingCycle.Status.OVERDUE);
    }

    @Test
    void positiveStatementCanMeetARoundedZeroMinimumWithoutBeingPaidInFull() {
        var policy = new Billing(31, 15, null, BigDecimal.ZERO, BigDecimal.ZERO);
        var cycle = open("2028-02-02", policy, Money.ZERO);
        cycle.postPurchase(money("0.01"), Money.ZERO, Money.ZERO, at("2028-02-10"));
        cycle.bill(at("2028-02-29"));
        var assessment = cycle.calculateAssessment(policy, BigDecimal.ZERO, BigDecimal.ZERO, cycle.cutoff());
        assertThat(cycle.getClosingOutstanding()).isEqualByComparingTo("0.01");
        assertThat(cycle.getMinimumDue()).isEqualByComparingTo("0.00");
        assertThat(assessment.paidAtCutoff()).isEqualByComparingTo("0.00");
        assertThat(assessment.missedMinimum()).isFalse();
        assertThat(assessment.interest().add(assessment.lateFee())).isEqualByComparingTo("0.00");
    }

    private static CreditCardBillingCycle open(String date, Billing policy, Money opening) {
        return CreditCardBillingCycle.open(UUID.randomUUID(), LocalDate.parse(date), policy, opening, at(date));
    }

    private static Instant at(String date) {
        return LocalDate.parse(date).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
    }

    private static Money money(String decimal) {
        return new Money(new BigDecimal(decimal));
    }
}

package com.apexbank.modules.loan.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoanRepaymentScheduleTest {
    private static final LocalDate JANUARY_31 = LocalDate.of(2028, 1, 31);

    @Test
    void zeroRateMatchesFixedVectorAndWithholdsFeeOnce() {
        var schedule = calculate("1200.00", 12, "0", "2.5");
        assertThat(schedule.regularEmi()).isEqualTo(new BigDecimal("100.00"));
        assertThat(schedule.finalEmi()).isEqualTo(new BigDecimal("100.00"));
        assertThat(schedule.processingFee()).isEqualTo(new BigDecimal("30.00"));
        assertThat(schedule.netProceeds()).isEqualTo(new BigDecimal("1170.00"));
        assertThat(schedule.totalInstallmentsPayable()).isEqualTo(new BigDecimal("1200.00"));
        assertThat(schedule.installments()).allSatisfy(item -> {
            assertThat(item.principal()).isEqualTo(new BigDecimal("100.00"));
            assertThat(item.interest()).isEqualTo(new BigDecimal("0.00"));
        });
    }

    @Test
    void finalPaymentClearsRoundingAndDatesUseTheOriginalDay() {
        var schedule = calculate("100.00", 3, "12", "0");
        assertThat(schedule.installments()).extracting(LoanRepaymentSchedule.Installment::dueDate)
                .containsExactly(LocalDate.of(2028, 2, 29), LocalDate.of(2028, 3, 31), LocalDate.of(2028, 4, 30));
        assertThat(schedule.installments()).extracting(LoanRepaymentSchedule.Installment::principal)
                .containsExactly(new BigDecimal("33.00"), new BigDecimal("33.33"), new BigDecimal("33.67"));
        assertThat(schedule.finalEmi()).isEqualTo(new BigDecimal("34.01"));
        assertThat(schedule.totalInterest()).isEqualTo(new BigDecimal("2.01"));
        assertThat(schedule.installments().getLast().remainingPrincipal()).isEqualTo(new BigDecimal("0.00"));
    }

    @Test
    void exactHalfPaisaInterestRoundsUpEvenWithARepeatingMonthlyRate() {
        var schedule = calculate("6.00", 1, "1", "0");
        assertThat(schedule.totalInterest()).isEqualTo(new BigDecimal("0.01"));
        assertThat(schedule.regularEmi()).isEqualTo(new BigDecimal("6.01"));
        assertThat(schedule.finalEmi()).isEqualTo(new BigDecimal("6.01"));
    }

    @Test
    void highRateScheduleReconcilesAndIsDeterministic() {
        var schedule = calculate("10000000.00", 360, "60", "10");
        assertThat(schedule).isEqualTo(calculate("10000000.00", 360, "60", "10"));
        assertThat(schedule.installments().stream().map(LoanRepaymentSchedule.Installment::principal)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualTo(schedule.grossAmount());
        assertThat(schedule.installments().stream().map(LoanRepaymentSchedule.Installment::interest)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualTo(schedule.totalInterest());
        assertThat(schedule.installments().stream().map(LoanRepaymentSchedule.Installment::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualTo(schedule.totalInstallmentsPayable());
    }

    @ParameterizedTest
    @CsvSource({"0,1,0", "0.01,360,0", "0.01,2,0", "1,360,60", "99999999999999999.99,1,60"})
    void rejectsSchedulesThatCannotSettleExactly(String principal, int months, String rate) {
        assertThatThrownBy(() -> calculate(principal, months, rate, "0")).isInstanceOf(IllegalArgumentException.class);
    }

    private static LoanRepaymentSchedule calculate(String principal, int months, String rate, String fee) {
        return LoanRepaymentSchedule.calculate(new BigDecimal(principal), months, new BigDecimal(rate),
                new BigDecimal(fee), JANUARY_31);
    }
}

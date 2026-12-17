package com.apexbank.modules.loan.domain;

import com.apexbank.modules.loan.domain.LoanClosurePricing.Installment;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LoanClosurePricingTest {
    private static final LocalDate ORIGINATED = LocalDate.parse("2028-01-31");

    @ParameterizedTest
    @CsvSource({
            "2028-01-30, 0.00",
            "2028-01-31, 0.00",
            "2028-02-15, 6.21",
            "2028-02-29, 12.00",
            "2028-03-01, 12.36",
            "2028-03-31, 23.05",
            "2028-04-30, 33.15",
            "2032-02-29, 33.15"
    })
    void pricesOnlyEarnedCalendarDaysIncludingLeapMonthAndFinalMaturity(LocalDate asOf, BigDecimal earned) {
        var price = LoanClosurePricing.calculate(ORIGINATED, asOf, new BigDecimal("1200.00"), new BigDecimal("2"),
                schedule(true));
        assertThat(price.interest()).isEqualByComparingTo(earned);
        assertThat(price.fee()).isEqualByComparingTo("24.00");
        assertThat(price.total()).isEqualByComparingTo(new BigDecimal("1224.00").add(earned));
    }

    @Test
    void advanceAllocationsExcludeTheirInterestAndRetainTheNextContractualPeriod() {
        var beforeAdvancedPeriodEnds = LoanClosurePricing.calculate(ORIGINATED, LocalDate.parse("2028-02-15"),
                new BigDecimal("1105.38"), BigDecimal.ZERO, schedule(false));
        assertThat(beforeAdvancedPeriodEnds.interest()).isEqualByComparingTo("0.00");
        var duringNextPeriod = LoanClosurePricing.calculate(ORIGINATED, LocalDate.parse("2028-03-15"),
                new BigDecimal("1105.38"), BigDecimal.ZERO, schedule(false));
        assertThat(duringNextPeriod.interest()).isEqualByComparingTo("5.35");
        assertThat(duringNextPeriod.total()).isEqualByComparingTo("1110.73");
        assertThat(duringNextPeriod.portions()).hasSize(2);
    }

    @Test
    void includesFrozenChargesWithoutExtraInterestOnAZeroRateLoan() {
        var request = new Installment(UUID.randomUUID(), LocalDate.parse("2028-02-29"), BigDecimal.ZERO,
                new BigDecimal("15.00"), true);
        var price = LoanClosurePricing.calculate(ORIGINATED, LocalDate.parse("2028-03-01"),
                new BigDecimal("1200.00"), BigDecimal.ZERO, List.of(request));
        assertThat(price.interest()).isEqualByComparingTo("0.00");
        assertThat(price.overdueCharges()).isEqualByComparingTo("15.00");
        assertThat(price.total()).isEqualByComparingTo("1215.00");
    }

    private static List<Installment> schedule(boolean firstUnpaid) {
        return List.of(
                new Installment(UUID.randomUUID(), LocalDate.parse("2028-02-29"), new BigDecimal("12.00"), BigDecimal.ZERO, firstUnpaid),
                new Installment(UUID.randomUUID(), LocalDate.parse("2028-03-31"), new BigDecimal("11.05"), BigDecimal.ZERO, true),
                new Installment(UUID.randomUUID(), LocalDate.parse("2028-04-30"), new BigDecimal("10.10"), BigDecimal.ZERO, true));
    }
}

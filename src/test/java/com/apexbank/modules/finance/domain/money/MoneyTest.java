package com.apexbank.modules.finance.domain.money;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MoneyTest {
    @ParameterizedTest
    @ValueSource(strings = {"1", "1.0", "1.00", "1.000", "1E+0"})
    void normalizesExactlyRepresentableAmounts(String amount) {
        assertThat(Money.positive(new BigDecimal(amount)).value()).isEqualTo(new BigDecimal("1.00"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-0.01", "0.001", "100000000000000000.00", "1e+2147483647", "1e-2147483647"})
    void rejectsUnsupportedPositiveAmounts(String amount) {
        assertThatIllegalArgumentException().isThrownBy(() -> Money.positive(new BigDecimal(amount)));
    }

    @Test
    void distinguishesBalancesAndPositiveAmounts() {
        assertThat(Money.nonnegative(BigDecimal.ZERO)).isEqualTo(Money.ZERO);
        assertThatIllegalArgumentException().isThrownBy(() -> Money.nonnegative(new BigDecimal("-0.01")));
    }

    @Test
    void addsAndSubtractsExactlyAndGuardsThePrecisionBoundary() {
        Money maximum = Money.positive(new BigDecimal("99999999999999999.99"));
        Money cent = Money.positive(new BigDecimal("0.01"));
        assertThat(maximum.subtract(cent).add(cent)).isEqualTo(maximum);
        assertThat(cent.subtract(cent)).isEqualTo(Money.ZERO);
        assertThatIllegalArgumentException().isThrownBy(() -> maximum.add(cent));
    }
}

package com.apexbank.modules.configuration.domain;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CreditCardPolicyTest {
    @Test
    void validatesTheCombinedRateAndPointValueAgainstSupportedPurchaseAmounts() {
        assertThatThrownBy(() -> policy("99999999999999999.99", "100", "0.01"))
                .isInstanceOf(IllegalArgumentException.class).hasCauseInstanceOf(ArithmeticException.class);
        assertThatThrownBy(() -> policy("100000000", "100000", "100000"))
                .isInstanceOf(IllegalArgumentException.class).hasCauseInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy("500", "0.12345", "0.25")).isInstanceOf(IllegalArgumentException.class);
        assertThat(policy("500", "2", "1000").rewards().valueOf(1000).value()).isEqualByComparingTo("1000000");
    }

    @Test
    void roundsEarningDownToWholePointsAndValuesThemExactly() {
        var rewards = policy("500", "0.1250", "0.25").rewards();
        var rate = rewards.pointsPerRupee().get("GENERAL");
        assertThat(CreditCardPolicy.Rewards.pointsFor(new BigDecimal("7.99"), rate)).isZero();
        long points = CreditCardPolicy.Rewards.pointsFor(new BigDecimal("79.99"), rate);
        assertThat(points).isEqualTo(9);
        assertThat(rewards.valueOf(points).value()).isEqualByComparingTo("2.25");
    }

    private static CreditCardPolicy policy(String maximum, String pointsPerRupee, String inrPerPoint) {
        var limit = new CreditCardPolicy.CreditLimit(BigDecimal.TEN, BigDecimal.valueOf(100), new BigDecimal(maximum));
        return new CreditCardPolicy(18, 70, 60, 2, 24, 365, limit,
                new CreditCardPolicy.Security(CreditCardPolicy.ActivationVerification.SESSION, 4, 3, 60, false),
                24, true, BigDecimal.ZERO, new CreditCardPolicy.Billing(31, 15, null, null, null),
                new CreditCardPolicy.Rewards(30, new BigDecimal(inrPerPoint), Map.of("GENERAL", new BigDecimal(pointsPerRupee))));
    }
}

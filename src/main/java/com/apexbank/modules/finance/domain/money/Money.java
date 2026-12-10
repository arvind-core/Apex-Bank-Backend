package com.apexbank.modules.finance.domain.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/** An exact INR value representable as NUMERIC(19,2). */
public record Money(BigDecimal value) {
    private static final BigDecimal MAXIMUM = new BigDecimal("99999999999999999.99");
    public static final Money ZERO = new Money(BigDecimal.ZERO);

    public Money {
        Objects.requireNonNull(value, "Amount is required");
        if (value.abs().compareTo(MAXIMUM) > 0) {
            throw new IllegalArgumentException("Amount exceeds supported precision");
        }
        BigDecimal exact = value.stripTrailingZeros();
        if (exact.scale() > 2) {
            throw new IllegalArgumentException("Amount requires fractional rounding");
        }
        value = exact.setScale(2, RoundingMode.UNNECESSARY);
    }

    public static Money positive(BigDecimal value) {
        Money amount = new Money(value);
        if (amount.value.signum() <= 0) {
            throw new IllegalArgumentException("Amount must be positive");
        }
        return amount;
    }

    public static Money nonnegative(BigDecimal value) {
        Money balance = new Money(value);
        if (balance.value.signum() < 0) {
            throw new IllegalArgumentException("Balance must be nonnegative");
        }
        return balance;
    }

    public Money add(Money other) {
        return new Money(value.add(other.value));
    }

    public Money subtract(Money other) {
        return new Money(value.subtract(other.value));
    }
}

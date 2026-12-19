package com.apexbank.modules.configuration.domain;

import com.apexbank.shared.money.Money;
import java.math.BigDecimal;

public record BranchFundingPolicy(BigDecimal minimum, BigDecimal maximum) {
    public BranchFundingPolicy {
        if (minimum == null || maximum == null) {
            throw new IllegalArgumentException("Both branch funding limits are required");
        }
        minimum = Money.positive(minimum).value();
        maximum = Money.positive(maximum).value();
        if (minimum.compareTo(maximum) > 0) {
            throw new IllegalArgumentException("Branch funding minimum must not exceed the maximum");
        }
    }

    public boolean permits(Money amount) {
        return amount.value().compareTo(minimum) >= 0 && amount.value().compareTo(maximum) <= 0;
    }
}

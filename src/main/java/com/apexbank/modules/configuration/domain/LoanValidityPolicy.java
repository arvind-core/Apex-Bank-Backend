package com.apexbank.modules.configuration.domain;

public record LoanValidityPolicy(Integer applicationValidityDays, Integer revisedOfferValidityDays) {
    public LoanValidityPolicy {
        if (!valid(applicationValidityDays) || !valid(revisedOfferValidityDays)) {
            throw new IllegalArgumentException("Loan validity periods must be between 1 and 90 days");
        }
    }

    private static boolean valid(Integer days) {
        return days != null && days >= 1 && days <= 90;
    }
}

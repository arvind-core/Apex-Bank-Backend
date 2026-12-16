package com.apexbank.modules.configuration.domain;

public record TrustScorePolicy(Integer statementPaidInFull, Integer statementMinimumMet, Integer statementMinimumMissed,
                               Integer installmentPaidOnTime, Integer installmentMissed, Integer loanPaidOffCleanly) {

    public TrustScorePolicy {
        requireWeight(statementPaidInFull, 0, 100);
        requireWeight(statementMinimumMet, 0, 100);
        requireWeight(statementMinimumMissed, -100, 0);
        requireWeight(installmentPaidOnTime, 0, 100);
        requireWeight(installmentMissed, -100, 0);
        requireWeight(loanPaidOffCleanly, 0, 100);
    }

    private static void requireWeight(Integer value, int minimum, int maximum) {
        if (value == null || value < minimum || value > maximum) {
            throw new IllegalArgumentException("Invalid Trust Score weight");
        }
    }
}

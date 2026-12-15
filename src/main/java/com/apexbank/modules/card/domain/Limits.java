package com.apexbank.modules.card.domain;

import com.apexbank.shared.money.Money;

public record Limits(Money domesticTransaction, Money domesticMonthly,
                     Money internationalTransaction, Money internationalMonthly) {

    public enum Type {
        DOMESTIC_PER_TRANSACTION, DOMESTIC_MONTHLY, INTERNATIONAL_PER_TRANSACTION, INTERNATIONAL_MONTHLY
    }

    public Limits {
        validate(domesticTransaction, domesticMonthly);
        validate(internationalTransaction, internationalMonthly);
    }

    private static void validate(Money perTransaction, Money monthly) {
        if (perTransaction.value().signum() < 0 || perTransaction.value().compareTo(monthly.value()) > 0) {
            throw new IllegalArgumentException("Debit card limits must be nonnegative and transaction limits must fit the monthly limits");
        }
    }

    public Money get(Type type) {
        return switch (type) {
            case DOMESTIC_PER_TRANSACTION -> domesticTransaction;
            case DOMESTIC_MONTHLY -> domesticMonthly;
            case INTERNATIONAL_PER_TRANSACTION -> internationalTransaction;
            case INTERNATIONAL_MONTHLY -> internationalMonthly;
        };
    }

    public Limits with(Type type, Money amount) {
        return switch (type) {
            case DOMESTIC_PER_TRANSACTION -> new Limits(amount, domesticMonthly, internationalTransaction, internationalMonthly);
            case DOMESTIC_MONTHLY -> new Limits(domesticTransaction, amount, internationalTransaction, internationalMonthly);
            case INTERNATIONAL_PER_TRANSACTION -> new Limits(domesticTransaction, domesticMonthly, amount, internationalMonthly);
            case INTERNATIONAL_MONTHLY -> new Limits(domesticTransaction, domesticMonthly, internationalTransaction, amount);
        };
    }
}

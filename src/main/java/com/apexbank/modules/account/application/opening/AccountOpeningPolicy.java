package com.apexbank.modules.account.application.opening;

import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.configuration.application.BankConfigurationService.AccountOpeningFunding;
import com.apexbank.shared.money.Money;
import java.util.Optional;

public final class AccountOpeningPolicy {
    private AccountOpeningPolicy() {}

    public static Optional<Money> amount(AccountOpeningFunding policy, AccountType type) {
        return switch (type) {
            case SAVINGS -> policy.savings();
            case CURRENT -> policy.current();
        };
    }
}

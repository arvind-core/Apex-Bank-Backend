package com.apexbank.modules.account.application.opening;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.finance.application.central.FundAccountOpening.NewAccount;
import com.apexbank.modules.finance.application.central.FundAccountOpening.OpenedAccount;
import jakarta.persistence.EntityManager;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class PrepareAccountOpening {
    private final EntityManager accounts;

    public NewAccount prepare(UUID customerId, UUID branchId, AccountType type) {
        return (amount, time) -> {
            Account account = Account.open(customerId, branchId, type, time);
            accounts.persist(account);
            accounts.flush();
            account.applyOpeningCredit(amount);
            return new OpenedAccount(account.getId(), account.getAccountNumber());
        };
    }
}

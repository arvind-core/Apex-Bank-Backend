package com.apexbank.modules.account.application.opening;

import com.apexbank.modules.account.domain.AccountType;
import java.math.BigDecimal;
import java.util.UUID;

public record CreatedAccount(UUID accountId, String accountNumber, AccountType accountType, String status,
                             Branch branch, BigDecimal balance, boolean isPrimaryForDefaultPhoneUpi) {
    public record Branch(UUID branchId, String branchCode, String ifsc, String name) {}
}

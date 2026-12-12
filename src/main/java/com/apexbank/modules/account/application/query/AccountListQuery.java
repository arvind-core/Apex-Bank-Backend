package com.apexbank.modules.account.application.query;

import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;

public record AccountListQuery(Status status, AccountType accountType, int page, int pageSize) {
    public AccountListQuery {
        if (page < 0 || pageSize < 1 || pageSize > 100) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account query.");
        }
    }

    public long offset() {
        return (long) page * pageSize;
    }
}

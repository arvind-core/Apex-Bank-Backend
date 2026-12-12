package com.apexbank.modules.account.application.transfer;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.modules.finance.application.history.TransactionHistory.Details;
import com.apexbank.modules.finance.application.history.TransactionHistory.Page;
import com.apexbank.modules.finance.application.history.TransactionHistory.Query;
import com.apexbank.shared.security.AuthenticatedIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadTransactions {
    private final AccountAccess access;
    private final TransactionHistory history;

    public Page list(AuthenticatedIdentity actor, Query query) {
        if (query.accountId() != null) {
            access.requireReadableAccount(actor, query.accountId());
        }
        return history.list(access.requireReadableCustomer(actor), query);
    }

    public Details get(AuthenticatedIdentity actor, String reference) {
        return history.get(access.requireReadableCustomer(actor), reference);
    }
}

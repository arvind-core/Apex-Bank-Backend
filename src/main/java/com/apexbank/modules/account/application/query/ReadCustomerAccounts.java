package com.apexbank.modules.account.application.query;

import com.apexbank.modules.account.application.query.AccountViews.Details;
import com.apexbank.modules.account.application.query.AccountViews.Page;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class ReadCustomerAccounts {
    private final AccountAccess access;
    private final AccountReadStore reads;

    public Page list(AuthenticatedIdentity identity, AccountListQuery query) {
        return reads.list(access.requireReadableCustomer(identity), query);
    }

    public Details details(AuthenticatedIdentity identity, UUID accountId) {
        return access.requireReadableAccount(identity, accountId);
    }
}

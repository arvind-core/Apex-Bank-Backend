package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends Repository<Account, UUID> {
    boolean existsByCustomerId(UUID customerId);

    boolean existsByIdAndCustomerIdAndStatusNot(UUID id, UUID customerId, Account.Status status);

    @Query("select a.accountType from Account a where a.customerId = :customerId and a.status <> :closed")
    Set<AccountType> findOccupiedTypes(@Param("customerId") UUID customerId, @Param("closed") Account.Status closed);
}

package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends Repository<Account, UUID> {
    boolean existsByCustomerId(UUID customerId);

    boolean existsByIdAndCustomerIdAndStatusNot(UUID id, UUID customerId, Account.Status status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :accountId and a.customerId = :customerId")
    Optional<Account> findOwnedForUpdate(@Param("accountId") UUID accountId, @Param("customerId") UUID customerId);

    @Query("select a.accountType from Account a where a.customerId = :customerId and a.status <> :closed")
    Set<AccountType> findOccupiedTypes(@Param("customerId") UUID customerId, @Param("closed") Account.Status closed);
}

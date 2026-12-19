package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.AccountType;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

public interface AccountRepository extends Repository<Account, UUID> {
    boolean existsByCustomerId(UUID customerId);

    boolean existsByIdAndCustomerIdAndStatusNot(UUID id, UUID customerId, Account.Status status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.customerId = :owner and a.id in :ids order by a.id")
    List<Account> lockOwnedAccounts(UUID owner, Set<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :accountId and a.customerId = :customerId")
    Optional<Account> findOwnedForUpdate(@Param("accountId") UUID accountId, @Param("customerId") UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select a from Account a
            where a.customerId = :customerId and a.branchId = :branchId and a.status in (ACTIVE, SUSPENDED)
            order by a.id
            """)
    List<Account> lockPotentialPaymentAccountsAtBranch(UUID customerId, UUID branchId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select a from Account a where a.customerId = :owner
            and (a.id = :moved or a.status in (ACTIVE, SUSPENDED, CLOSURE_COOLING))
            order by a.id
            """)
    List<Account> lockRelocationAccounts(UUID owner, UUID moved);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :accountId and a.branchId = :branchId")
    Optional<Account> findAtBranchForUpdate(UUID accountId, UUID branchId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id = :accountId")
    Optional<Account> findByIdForUpdate(UUID accountId);

    @Query("""
            select a.id as accountId, a.status as status, coalesce(a.suspendedUntil, a.closureCoolingEndsAt) as deadline,
                   a.updatedAt as generation from Account a
            where a.suspendedUntil <= :now or a.closureCoolingEndsAt <= :now
            order by deadline, a.id
            """)
    List<DueLifecycle> findDueLifecycles(Instant now, Pageable limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select a from Account a
            where (a.id = :source and a.customerId = :owner)
                or (a.id = :destination and (:anyDestination = true or a.customerId = :owner))
            order by a.id
            """)
    List<Account> lockForTransfer(UUID source, UUID destination, UUID owner, boolean anyDestination);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Account a where a.id in :ids order by a.id")
    List<Account> lockForMoneyRequest(List<UUID> ids);

    interface DueLifecycle {
        UUID getAccountId();
        Account.Status getStatus();
        Instant getDeadline();
        Instant getGeneration();
    }

    @Query("select a.accountType from Account a where a.customerId = :customerId and a.status <> :closed")
    Set<AccountType> findOccupiedTypes(@Param("customerId") UUID customerId, @Param("closed") Account.Status closed);
}

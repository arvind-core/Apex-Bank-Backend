package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.domain.AccountClosureRequest;
import com.apexbank.modules.account.domain.AccountClosureRequest.Status;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface AccountClosureRequestRepository extends Repository<AccountClosureRequest, UUID> {
    AccountClosureRequest saveAndFlush(AccountClosureRequest request);

    void delete(AccountClosureRequest request);

    Optional<AccountClosureRequest> findById(UUID requestId);

    boolean existsByAccountIdAndStatus(UUID accountId, Status status);

    boolean existsByAccountIdAndStatusAndValidTillAfter(UUID accountId, Status status, Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AccountClosureRequest r where r.id = :requestId")
    Optional<AccountClosureRequest> findForUpdate(UUID requestId);

    @Query("""
            select r.accountId from AccountClosureRequest r where r.id = :requestId
            and (:owner is null or r.customerId = :owner)
            and (:branch is null or exists (select a.id from Account a where a.id = r.accountId and a.branchId = :branch))
            """)
    Optional<UUID> findScopedAccount(UUID requestId, UUID owner, UUID branch);

    @Query("""
            select r from AccountClosureRequest r where r.validTill > :now
            and (:customer is null or r.customerId = :customer)
            and (:accountId is null or r.accountId = :accountId)
            and (:status is null or r.status = :status)
            and (:branch is null or exists (select a.id from Account a where a.id = r.accountId and a.branchId = :branch))
            """)
    Page<AccountClosureRequest> list(UUID customer, UUID branch, UUID accountId, Status status, Instant now, Pageable page);

    @Modifying
    @Query("delete from AccountClosureRequest r where r.accountId = :accountId and r.validTill <= :now")
    int removeExpiredForAccount(UUID accountId, Instant now);

    default int removeExpiredBatch(Instant now) {
        return removeExpiredBatch(now, 100);
    }

    @Modifying
    @Query(value = """
            delete from account_closure_request where id in (
                select id from account_closure_request where valid_till <= :now
                order by valid_till, id limit :batchSize for update skip locked
            )
            """, nativeQuery = true)
    int removeExpiredBatch(Instant now, int batchSize);
}

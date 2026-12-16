package com.apexbank.modules.card.infrastructure.persistence;

import com.apexbank.modules.card.domain.CreditCardApplication;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface CreditCardApplicationRepository extends Repository<CreditCardApplication, UUID> {

    CreditCardApplication saveAndFlush(CreditCardApplication application);

    Optional<CreditCardApplication> findByIdAndCustomerId(UUID id, UUID customerId);

    Optional<CreditCardApplication> findByIdAndBranchId(UUID id, UUID branchId);

    @Query("select a.customerId from CreditCardApplication a where a.id = :id and a.branchId = :branchId")
    Optional<UUID> findApplicant(UUID id, UUID branchId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from CreditCardApplication a where a.id = :id and a.branchId = :branchId")
    Optional<CreditCardApplication> lockAtBranch(UUID id, UUID branchId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from CreditCardApplication a where a.customerId = :customerId and a.status = APPLICATION")
    Optional<CreditCardApplication> lockPending(UUID customerId);

    @Query("""
            select a from CreditCardApplication a
            where a.branchId = coalesce(:branch, a.branchId)
              and a.customerId = coalesce(:customer, a.customerId)
              and a.createdAt >= :fromTime and a.createdAt < :untilTime
              and (:state is null or
                   case when a.status = APPLICATION and a.validTill <= :now then 'EXPIRED'
                        else cast(a.status as String) end = :state)
            """)
    Page<CreditCardApplication> list(UUID branch, UUID customer, Instant fromTime, Instant untilTime,
                                     String state, Instant now, Pageable page);
}

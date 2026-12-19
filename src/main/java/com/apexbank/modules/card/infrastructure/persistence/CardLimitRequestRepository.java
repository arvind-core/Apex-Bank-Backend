package com.apexbank.modules.card.infrastructure.persistence;

import com.apexbank.modules.card.domain.CardLimitRequest;
import com.apexbank.modules.card.domain.Limits;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface CardLimitRequestRepository extends Repository<CardLimitRequest, UUID> {

    CardLimitRequest saveAndFlush(CardLimitRequest request);

    @Query("select r from CardLimitRequest r where r.debitCardId = :cardId and r.status = PENDING")
    List<CardLimitRequest> findPending(UUID cardId);

    @Query("select r from CardLimitRequest r where r.debitCardId = :cardId and r.limitType = :type and r.status = PENDING")
    Optional<CardLimitRequest> findPendingDebit(UUID cardId, String type);

    default Optional<CardLimitRequest> findPending(UUID cardId, Limits.Type type) {
        return findPendingDebit(cardId, type.name());
    }

    Optional<CardLimitRequest> findByCreditCardIdAndStatus(UUID creditCardId, CardLimitRequest.Status status);

    Optional<CardLimitRequest> findByIdAndCreditCardId(UUID id, UUID creditCardId);

    @Query("""
            select r from CardLimitRequest r where r.id = :id and coalesce(r.reviewedBranchId, r.liveReviewBranchId, r.submittedBranchId) = :branch
                and r.creditCardId is not null
            """)
    Optional<CardLimitRequest> findCreditAtBranch(UUID id, UUID branch);

    @Query("""
            select r.customerId as customerId, r.creditCardId as creditCardId from CardLimitRequest r
            where r.id = :id and coalesce(r.reviewedBranchId, r.liveReviewBranchId, r.submittedBranchId) = :branch and r.creditCardId is not null
            """)
    Optional<CreditReviewTarget> findCreditReviewTarget(UUID id, UUID branch);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select r from CardLimitRequest r where r.id = :id and coalesce(r.reviewedBranchId, r.liveReviewBranchId, r.submittedBranchId) = :branch
                and r.creditCardId is not null
            """)
    Optional<CardLimitRequest> lockCreditAtBranch(UUID id, UUID branch);

    interface CreditReviewTarget {
        UUID getCustomerId();
        UUID getCreditCardId();
    }

    @Query("""
            select r from CardLimitRequest r
            where r.creditCardId is not null and (:branch is null or coalesce(r.reviewedBranchId, r.liveReviewBranchId, r.submittedBranchId) = :branch)
              and r.customerId = coalesce(:customer, r.customerId) and r.creditCardId = coalesce(:card, r.creditCardId)
              and r.createdAt >= :fromTime and r.createdAt < :untilTime
              and (:state is null or
                   case when r.status = PENDING and r.validTill <= :now then 'EXPIRED'
                        else cast(r.status as String) end = :state)
            """)
    Page<CardLimitRequest> listCredit(UUID branch, UUID customer, UUID card, Instant fromTime, Instant untilTime,
                                      String state, Instant now, Pageable page);

    @Query("""
            select r from CardLimitRequest r
            where r.id = :id and exists (select 1 from Account a where a.id = r.accountId and a.branchId = :branch)
            """)
    Optional<CardLimitRequest> findAtBranch(UUID id, UUID branch);

    @Query("""
            select r.accountId from CardLimitRequest r
            where r.id = :id and exists (select 1 from Account a where a.id = r.accountId and a.branchId = :branch)
            """)
    Optional<UUID> findAccountAtBranch(UUID id, UUID branch);

    @Query("""
            select r from CardLimitRequest r
            where exists (select 1 from Account a where a.id = r.accountId and a.branchId = :branch)
              and r.customerId = coalesce(:customer, r.customerId)
              and r.debitCardId = coalesce(:card, r.debitCardId)
              and r.createdAt >= :fromTime and r.createdAt < :untilTime
              and case when r.status = PENDING and r.validTill <= :now then 'EXPIRED'
                       else cast(r.status as String) end =
                  coalesce(:state, case when r.status = PENDING and r.validTill <= :now then 'EXPIRED'
                       else cast(r.status as String) end)
            """)
    Page<CardLimitRequest> list(UUID branch, UUID customer, UUID card, Instant fromTime, Instant untilTime,
                                String state, Instant now, Pageable page);
}

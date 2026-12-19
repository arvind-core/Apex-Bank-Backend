package com.apexbank.modules.loan.infrastructure.persistence;

import com.apexbank.modules.loan.domain.LoanApplication;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface LoanApplicationRepository extends Repository<LoanApplication, UUID> {
    @Query("select a.customerId from LoanApplication a where a.id = :id and coalesce(a.reviewBranchId, a.branchId) = :branch")
    Optional<UUID> findApplicant(UUID id, UUID branch);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from LoanApplication a where a.id = :id and a.customerId = :owner")
    Optional<LoanApplication> lockOwned(UUID id, UUID owner);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select a from LoanApplication a where a.customerId = :owner and a.loanProductId = :product
            and a.status in (PENDING_REVIEW, OFFER_PENDING, ACCEPTED_AWAITING_FUNDS)
            """)
    Optional<LoanApplication> lockActive(UUID owner, UUID product);

    LoanApplication saveAndFlush(LoanApplication application);

    void delete(LoanApplication application);

    void flush();
}

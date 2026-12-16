package com.apexbank.modules.loan.infrastructure.persistence;

import com.apexbank.modules.loan.domain.LoanProduct;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface LoanProductRepository extends Repository<LoanProduct, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from LoanProduct p where p.id = :id")
    Optional<LoanProduct> lockById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select p from LoanProduct p where p.id = :id")
    Optional<LoanProduct> lockForSubmission(UUID id);

    LoanProduct saveAndFlush(LoanProduct product);
}

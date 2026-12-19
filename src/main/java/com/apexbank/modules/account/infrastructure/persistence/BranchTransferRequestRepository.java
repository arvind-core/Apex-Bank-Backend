package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.domain.BranchTransferRequest;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface BranchTransferRequestRepository extends Repository<BranchTransferRequest, UUID> {
    BranchTransferRequest saveAndFlush(BranchTransferRequest request);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from BranchTransferRequest r where r.id = :id")
    Optional<BranchTransferRequest> findForUpdate(UUID id);

    void flush();
}

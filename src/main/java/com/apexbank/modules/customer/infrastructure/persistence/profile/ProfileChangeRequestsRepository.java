package com.apexbank.modules.customer.infrastructure.persistence.profile;

import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest.Status;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface ProfileChangeRequestsRepository extends JpaRepository<ProfileChangeRequest, UUID> {
    Optional<ProfileChangeRequest> findByIdAndBranchId(UUID id, UUID branchId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ProfileChangeRequest> findLockedByIdAndBranchId(UUID id, UUID branchId);

    Optional<ProfileChangeRequest> findByIdAndCustomerId(UUID id, UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ProfileChangeRequest> findLockedByIdAndCustomerId(UUID id, UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<ProfileChangeRequest> findLockedByCustomerIdAndStatus(UUID customerId, Status status);
}

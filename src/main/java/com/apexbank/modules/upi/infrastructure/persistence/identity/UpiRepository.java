package com.apexbank.modules.upi.infrastructure.persistence.identity;

import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiType;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface UpiRepository extends Repository<Upi, UUID> {

    Upi saveAndFlush(Upi upi);

    Optional<Upi> findById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from Upi u where u.customerId = :customerId and u.type = :type")
    Optional<Upi> lockByCustomerAndType(UUID customerId, UpiType type);

    @Transactional(readOnly = true)
    boolean existsByCustomerIdAndType(
            UUID customerId,
            UpiType type
    );
}
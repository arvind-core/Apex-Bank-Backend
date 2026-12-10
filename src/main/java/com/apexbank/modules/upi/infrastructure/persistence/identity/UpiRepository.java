package com.apexbank.modules.upi.infrastructure.persistence.identity;

import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiType;
import java.util.UUID;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface UpiRepository extends Repository<Upi, UUID> {

    Upi saveAndFlush(Upi upi);

    @Transactional(readOnly = true)
    boolean existsByCustomerIdAndType(
            UUID customerId,
            UpiType type
    );
}
package com.apexbank.modules.upi.infrastructure.persistence.identity;

import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiType;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface UpiRepository extends Repository<Upi, UUID> {

    Upi saveAndFlush(Upi upi);

    Optional<Upi> findById(UUID id);

    void delete(Upi upi);

    void flush();

    @Query("""
            select u.id as upiId, u.accountId as accountId, u.upiAddress as address, u.updatedAt as updatedAt
            from Upi u where u.customerId = :customer and u.type = DEFAULT_PHONE
            """)
    Optional<PhoneMapping> observeDefaultPhone(UUID customer);

    interface PhoneMapping extends PaymentMapping {
        String getAddress();
        Instant getUpdatedAt();
    }

    List<Upi> findByCustomerIdOrderByTypeDescCreatedAtAscIdAsc(UUID customerId);

    Optional<Upi> findByIdAndCustomerId(UUID id, UUID customerId);

    Optional<Upi> findByAccountIdAndCustomPrimaryTrue(UUID accountId);

    long countByAccountIdAndType(UUID accountId, UpiType type);

    @Query("""
            select u.id as upiId, u.accountId as accountId
            from Upi u
            where u.upiAddress = :address and u.status = ACTIVE and (:phone = false or u.type = DEFAULT_PHONE)
            """)
    Optional<PaymentMapping> findPaymentMapping(String address, boolean phone);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from Upi u where u.id = :upiId")
    Optional<Upi> lockPaymentMapping(UUID upiId);

    @Query("""
            select u.id as upiId, u.accountId as accountId from Upi u
            where u.id = :upiId and u.customerId = :customerId and u.status = ACTIVE
            """)
    Optional<PaymentMapping> findOwnedPaymentMapping(UUID upiId, UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from Upi u where u.id in :ids order by u.id")
    List<Upi> lockPaymentMappings(Collection<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select u from Upi u where u.customerId = :customer
                and (u.type = DEFAULT_PHONE or u.type = CUSTOM and u.accountId = :account)
            order by u.id
            """)
    List<Upi> lockForAccountClosure(UUID customer, UUID account);

    interface PaymentMapping {
        UUID getUpiId();
        UUID getAccountId();
    }

    @Modifying
    @Query("delete from Upi u where u.id = :id and u.customerId = :customerId and u.type = CUSTOM")
    int deleteCustom(UUID id, UUID customerId);

    @Modifying
    @Query("delete from Upi u where u.accountId = :accountId and u.customerId = :customerId and u.type = CUSTOM")
    void deleteCustomForClosedAccount(UUID accountId, UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from Upi u where u.customerId = :customerId and u.type = :type")
    Optional<Upi> lockByCustomerAndType(UUID customerId, UpiType type);

    @Transactional(readOnly = true)
    boolean existsByCustomerIdAndType(
            UUID customerId,
            UpiType type
    );
}
package com.apexbank.modules.card.infrastructure.persistence;

import com.apexbank.modules.card.domain.DebitCard;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface DebitCardRepository extends Repository<DebitCard, UUID> {
    DebitCard saveAndFlush(DebitCard card);

    @Query(value = """
            SELECT dc.* FROM debit_card dc JOIN account a ON a.id = dc.account_id
             WHERE a.customer_id = :customerId ORDER BY dc.created_at DESC, dc.id
            """, nativeQuery = true)
    List<DebitCard> findOwned(UUID customerId);

    @Query(value = """
            SELECT dc.* FROM debit_card dc JOIN account a ON a.id = dc.account_id
             WHERE dc.id = :id AND a.customer_id = :customerId
            """, nativeQuery = true)
    Optional<DebitCard> findOwned(UUID customerId, UUID id);

    @Query(value = """
            SELECT dc.account_id FROM debit_card dc JOIN account a ON a.id = dc.account_id
             WHERE dc.id = :id AND a.customer_id = :customerId
            """, nativeQuery = true)
    Optional<UUID> findOwnedAccountId(UUID customerId, UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from DebitCard c where c.id = :id")
    Optional<DebitCard> lockById(UUID id);

    @Query(value = """
            SELECT dc.* FROM debit_card dc
             WHERE dc.account_id = :accountId
               AND dc.status NOT IN ('REPLACED', 'EXPIRED', 'CLOSED', 'PERMANENTLY_UNUSABLE')
               FOR UPDATE
            """, nativeQuery = true)
    Optional<DebitCard> lockCurrent(UUID accountId);

    Optional<DebitCard> findFirstByAccountIdOrderByCreatedAtDescIdDesc(UUID accountId);

    @Query("""
            select c.id as cardId, c.accountId as accountId, a.customerId as customerId
              from DebitCard c, Account a where c.accountId = a.id and c.expiresAt <= :now
               and c.status in (ISSUED, ACTIVE, BLOCKED) order by c.expiresAt, c.id
            """)
    List<DueCard> findElapsed(Instant now, Pageable page);

    interface DueCard {
        UUID getCardId();
        UUID getAccountId();
        UUID getCustomerId();
    }
}

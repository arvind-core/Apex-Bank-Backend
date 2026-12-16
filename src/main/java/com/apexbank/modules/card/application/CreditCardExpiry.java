package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.infrastructure.persistence.CardLimitRequestRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CreditCardExpiry {
    private static final int BATCH_SIZE = 100;
    private final CreditCards cards;
    private final CardLimitRequestRepository requests;
    private final EntityManager records;
    private final AuditRecorder audit;

    @Transactional
    public int expireBatch() {
        var now = cards.now();
        var expired = records.createQuery("""
                from CreditCard c where c.expiresAt <= :now and c.status in (ISSUED, ACTIVE, BLOCKED)
                order by c.expiresAt, c.id
                """, CreditCard.class).setParameter("now", now).setMaxResults(BATCH_SIZE)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        int count = 0;
        for (var card : expired) {
            var previous = card.getStatus();
            if (card.expire(now)) {
                requests.findByCreditCardIdAndStatus(card.getId(), Status.PENDING).ifPresent(request -> request.invalidate(now));
                audit.recordSystemEvent("CREDIT_CARD_EXPIRY_RECORDED", "CREDIT_CARD", card.getId().toString(),
                        AuditState.status(previous.name()), AuditState.status(card.getStatus().name()), null);
                count++;
            }
        }
        var cutoff = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        int applications = records.createNativeQuery("""
                DELETE FROM credit_card_application WHERE id IN (
                    SELECT id FROM credit_card_application
                    WHERE valid_till <= :cutoff AND status IN ('APPLICATION', 'EXPIRED')
                    ORDER BY valid_till, id LIMIT :batch FOR UPDATE SKIP LOCKED
                )
                """).setParameter("cutoff", cutoff).setParameter("batch", BATCH_SIZE).executeUpdate();
        int limitRequests = records.createNativeQuery("""
                DELETE FROM card_limit_request WHERE id IN (
                    SELECT id FROM card_limit_request
                    WHERE valid_till <= :cutoff AND credit_card_id IS NOT NULL AND status IN ('PENDING', 'EXPIRED')
                    ORDER BY valid_till, id LIMIT :batch FOR UPDATE SKIP LOCKED
                )
                """).setParameter("cutoff", cutoff).setParameter("batch", BATCH_SIZE).executeUpdate();
        return count + applications + limitRequests;
    }
}

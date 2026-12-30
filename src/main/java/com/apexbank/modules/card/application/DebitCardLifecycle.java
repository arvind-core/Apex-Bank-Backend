package com.apexbank.modules.card.application;

import java.util.function.BooleanSupplier;
import com.apexbank.shared.scheduling.MaintenanceRequested;
import com.apexbank.modules.account.application.lifecycle.AccountClosed;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.infrastructure.persistence.CardLimitRequestRepository;
import com.apexbank.modules.card.infrastructure.persistence.DebitCardRepository;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class DebitCardLifecycle {
    private final DebitCardRepository cards;
    private final CardLimitRequestRepository requests;
    private final DebitCardAccess access;
    private final AccountAccess accounts;
    private final AuditRecorder audit;
    private final PlatformTransactionManager transactions;

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void closeOnAccountClosure(AccountClosed event) {
        cards.lockCurrent(event.accountId()).ifPresent(card -> {
            var before = card.getStatus();
            card.recordAccountClosure(event.closedAt());
            record(null, event.branchId(), card, before, "DEBIT_CARD_ACCOUNT_CLOSED", null, event.closedAt());
        });
    }

    public void expireBatch() {
        expireBatch(() -> true);
    }

    private void expireBatch(BooleanSupplier canStart) {
        var tx = new TransactionTemplate(transactions);
        for (var due : cards.findElapsed(access.now(), PageRequest.of(0, 100))) {
            if (!canStart.getAsBoolean()) {
                break;
            }
            tx.executeWithoutResult(transaction -> {
                var account = accounts.lockForDebitCard(due.getCustomerId(), due.getAccountId());
                cards.lockById(due.getCardId()).ifPresent(card -> {
                    var now = access.now();
                    if (card.getStatus().current() && card.statusAt(now) == DebitCard.Status.EXPIRED) {
                        expire(null, account.branchId(), card, now);
                    }
                });
            });
        }
    }

    void expire(AuthenticatedIdentity actor, UUID branchId, DebitCard card, Instant now) {
        var before = card.getStatus();
        card.recordElapsedExpiry(now);
        record(actor, branchId, card, before, "DEBIT_CARD_EXPIRY_RECORDED", null, now);
    }

    void record(AuthenticatedIdentity actor, UUID branchId, DebitCard card, DebitCard.Status before,
                String action, String reason, Instant now) {
        for (var request : requests.findPending(card.getId())) {
            request.invalidate(now);
            if (request.getStatus() == Status.INVALIDATED) {
                var amount = new Money(request.getRequestedLimit());
                event(actor, branchId, "DEBIT_CARD_LIMIT_REQUEST_INVALIDATED", "CARD_LIMIT_REQUEST", request.getId(),
                        AuditState.debitCardLimit(card.getId(), request.getLimitType().name(), "PENDING", amount),
                        AuditState.debitCardLimit(card.getId(), request.getLimitType().name(), "INVALIDATED", amount),
                        reason);
            }
        }
        event(actor, branchId, action, "DEBIT_CARD", card.getId(), AuditState.status(before.name()),
                AuditState.status(card.getStatus().name()), reason);
    }

    private void event(AuthenticatedIdentity actor, UUID branchId, String action, String type, UUID id,
                       AuditState before, AuditState after, String reason) {
        if (actor == null) {
            audit.recordSystemEvent(action, type, id.toString(), before, after, reason);
        } else {
            audit.recordActorEvent(actor.userId(), actor.role(), branchId, action, type, id.toString(), before, after, reason);
        }
    }

    @EventListener
    public void onMaintenance(MaintenanceRequested event) {
        if (event.kind() != MaintenanceRequested.Kind.DEBIT_CARD_EXPIRY || !event.canStart()) {
            return;
        }
        expireBatch(event::canStart);
    }
}

package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.lifecycle.AccountClosed;
import com.apexbank.modules.account.application.lifecycle.AccountPaymentSourceCheck;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.domain.CardLimitRequest.Status;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.infrastructure.persistence.CardLimitRequestRepository;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.card.application.CreditCards.Action.AUTOPAY;

@Service
@RequiredArgsConstructor
public class CreditCardPaymentAccounts {
    private final AccountAccess accounts;
    private final CreditCards cards;
    private final CreditCardBilling billing;
    private final CardLimitRequestRepository limits;
    private final AuditRecorder audit;
    private final EntityManager records;
    private final PlatformTransactionManager transactions;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Selection get(AuthenticatedIdentity actor, UUID cardId) {
        return new Selection(cards.read(actor, cardId).getAutomaticPaymentAccountId());
    }

    public Result set(AuthenticatedIdentity actor, UUID cardId, UUID source, UUID proof, String ip) {
        var builder = RequestFingerprint.builder("CreditCardAutomaticPaymentAccount").uuid("card", cardId);
        var request = (source == null ? builder.absent("source") : builder.uuid("source", source)).build();
        if (proof == null) {
            return new Pending(cards.otp().startCardAction(actor, cardId, AUTOPAY.proofAction, request, ip,
                    () -> CreditCards.generation(lockAfterSource(actor, cardId, source), AUTOPAY)));
        }
        return new TransactionTemplate(transactions).execute(tx -> {
            var card = lockAfterSource(actor, cardId, source);
            cards.otp().consumeCardAction(actor, cardId, AUTOPAY.proofAction, request, CreditCards.generation(card, AUTOPAY), proof);
            card.setAutomaticPaymentAccount(source, cards.now());
            audit.recordActorEvent(actor.userId(), actor.role(), null, "CREDIT_CARD_AUTOMATIC_PAYMENT_ACCOUNT_CHANGED",
                    "CREDIT_CARD", cardId.toString());
            return new Selected(new Selection(source));
        });
    }

    private CreditCard lockAfterSource(AuthenticatedIdentity actor, UUID cardId, UUID source) {
        if (source != null) {
            var account = accounts.lockCreditCardPaymentSource(accounts.lockCustomer(actor), source);
            if (!account.active()) {
                throw CreditCards.conflict("INVALID_PAYMENT_ACCOUNT", "Automatic payments require an eligible active account.");
            }
        }
        var card = cards.lock(actor, cardId);
        CreditCards.requireActionState(card, AUTOPAY, cards.now());
        return card;
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCompatibleAccountOperation(AccountPaymentSourceCheck check) {
        var linked = records.createQuery("select count(c) from CreditCard c where c.automaticPaymentAccountId = :account", Long.class)
                .setParameter("account", check.accountId()).getSingleResult();
        if (linked != 0) {
            String code = check.operation() == AccountPaymentSourceCheck.Operation.CLOSURE
                    ? "ACCOUNT_NOT_ELIGIBLE_FOR_CLOSURE" : "ACCOUNT_SUSPENSION_NOT_ALLOWED";
            throw CreditCards.conflict(code, "Change or remove the credit card automatic-payment instruction before proceeding.");
        }
    }

    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void resolveClosedSource(AccountClosed event) {
        var linked = records.createQuery("""
                from CreditCard c where c.automaticPaymentAccountId = :account order by c.id
                """, CreditCard.class).setParameter("account", event.accountId()).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList();
        for (var card : linked) {
            card.setAutomaticPaymentAccount(null, event.closedAt());
            audit.recordSystemEvent("CREDIT_CARD_AUTOMATIC_PAYMENT_SOURCE_CLOSED", "CREDIT_CARD", card.getId().toString(),
                    null, null, null);
        }
    }

    @Transactional
    public Closed close(AuthenticatedIdentity actor, UUID cardId) {
        var card = cards.lock(actor, cardId);
        if (card.getStatus() == CreditCard.Status.CLOSED) {
            return new Closed(cardId, card.getStatus().name());
        }
        LocalDate today = LocalDate.ofInstant(cards.now(), CreditCardBillingCycle.BUSINESS_ZONE);
        var bills = records.createQuery("""
                select count(c) from CreditCardBillingCycle c where c.creditCardId = :card
                    and (c.remainingPrincipal > 0 or c.remainingCharges > 0
                        or (c.billedAt is not null and c.dueDate < :today and c.assessedAt is null and c.closingOutstanding > 0))
                """, Long.class).setParameter("card", cardId).setParameter("today", today).getSingleResult();
        var lots = records.createQuery("""
                select count(l) from CreditCardRewardLot l where l.creditCardId = :card and l.remainingPoints > 0
                """, Long.class).setParameter("card", cardId).getSingleResult();
        if (bills != 0 || lots != 0 || card.getOutstandingAmount().signum() != 0 || card.getCreditBalance().signum() != 0) {
            throw CreditCards.conflict("CREDIT_CARD_OBLIGATION_OUTSTANDING",
                    "Settle credit, billed obligations, and rewards before closing the card.");
        }
        var open = billing.lockOpen(cardId);
        if (open != null && open.collectible().equals(Money.ZERO)) {
            open.close();
        }
        var now = cards.now();
        limits.findByCreditCardIdAndStatus(cardId, Status.PENDING).ifPresent(request -> request.invalidate(now));
        card.close(now);
        audit.recordActorEvent(actor.userId(), actor.role(), null, "CREDIT_CARD_CLOSED", "CREDIT_CARD", cardId.toString());
        return new Closed(cardId, card.getStatus().name());
    }

    public sealed interface Result permits Selected, Pending {}
    public record Pending(Challenge verification) implements Result {}
    public record Selected(Selection selection) implements Result {}
    public record Selection(UUID accountId) {}
    public record Closed(UUID cardId, String status) {}
}

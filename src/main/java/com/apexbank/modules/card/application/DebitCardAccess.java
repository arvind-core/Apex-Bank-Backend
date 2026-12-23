package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.account.application.query.AccountAccess.DebitCardAccount;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.infrastructure.persistence.DebitCardRepository;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class DebitCardAccess {
    private final AccountAccess accounts;
    private final DebitCardRepository cards;
    private final Clock clock;
    private final AuditRecorder audit;

    LockedCard lock(AuthenticatedIdentity actor, UUID cardId) {
        UUID customer = accounts.lockCustomer(actor);
        UUID accountId = cards.findOwnedAccountId(customer, cardId).orElseThrow(DebitCardAccess::notFound);
        var account = accounts.lockForDebitCard(customer, accountId);
        return new LockedCard(cards.lockById(cardId).orElseThrow(DebitCardAccess::notFound), account);
    }

    LockedCard lockForReveal(AuthenticatedIdentity actor, UUID cardId) {
        UUID customer = accounts.lockCustomer(actor);
        UUID accountId = cards.findOwnedAccountId(customer, cardId).orElseThrow(DebitCardAccess::notFound);
        var account = accounts.lockForDebitCardReveal(customer, accountId);
        return new LockedCard(cards.lockById(cardId).orElseThrow(DebitCardAccess::notFound), account);
    }

    Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    void audit(AuthenticatedIdentity actor, DebitCard card, String action) {
        audit.recordActorEvent(actor.userId(), actor.role(), null, action, "DEBIT_CARD", card.getId().toString());
    }

    void auditChange(AuthenticatedIdentity actor, DebitCard card, String action,
                     AuditState previous, AuditState current, String reason) {
        audit.recordActorEvent(actor.userId(), actor.role(), null, action, "DEBIT_CARD", card.getId().toString(),
                previous, current, reason);
    }

    static void requireEligible(DebitCardAccount account, DebitCardPolicy policy) {
        if (!eligibleType(account.type(), policy) || !account.active()) {
            throw new ApexBankException("CARD_NOT_ELIGIBLE", HttpStatus.CONFLICT,
                    "The linked account is not eligible for this debit card operation.");
        }
    }

    static boolean eligibleType(AccountType type, DebitCardPolicy policy) {
        return switch (type) {
            case SAVINGS -> policy.savingsEligible();
            case CURRENT -> policy.currentEligible();
        };
    }

    static void requireUsable(DebitCard.Status status) {
        requireNonterminal(status);
        if (status == DebitCard.Status.BLOCKED) {
            throw new ApexBankException("CARD_BLOCKED", HttpStatus.CONFLICT, "The debit card is blocked.");
        }
    }

    static void requireNonterminal(DebitCard.Status status) {
        switch (status) {
            case EXPIRED -> throw new ApexBankException("CARD_EXPIRED", HttpStatus.CONFLICT, "The debit card has expired.");
            case REPLACED, CLOSED, PERMANENTLY_UNUSABLE -> throw new ApexBankException(
                    "CARD_PERMANENTLY_UNUSABLE", HttpStatus.CONFLICT, "The debit card is permanently unusable.");
            case ISSUED, ACTIVE, BLOCKED -> { }
        }
    }

    static ApexBankException notFound() {
        return new ApexBankException("CARD_NOT_FOUND", HttpStatus.NOT_FOUND, "Debit card not found.");
    }

    record LockedCard(DebitCard card, DebitCardAccount account) {
        String activationGeneration() {
            return card.getId() + ":" + account.lastChangedAt();
        }
    }
}

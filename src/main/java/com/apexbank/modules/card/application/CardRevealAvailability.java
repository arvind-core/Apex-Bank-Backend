package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.auth.application.session.CustomerRevealSession;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.time.DatabaseTime;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
class CardRevealAvailability {
    private static final Capabilities UNAVAILABLE = new Capabilities(false, false);

    private final Environment environment;
    private final CardCvvKeys cvvKeys;
    private final DebitCardSecurity numbers;
    private final AccountAccess accounts;
    private final BankConfigurationService policies;
    private final CustomerRevealSession sessions;
    private final DatabaseTime time;

    boolean numberEnabled() {
        return AuthHttpActivation.cardNumberReveal(environment) && numbers.numberAvailable();
    }

    boolean cvvEnabled(int keyVersion) {
        return AuthHttpActivation.cardCvvReveal(environment) && cvvKeys.available(keyVersion);
    }

    Instant now() {
        return time.now();
    }

    Capabilities forDebitDetail(AuthenticatedIdentity actor, DebitCard card) {
        if (!anyEnabled(card.getCvvKeyVersion())) {
            return UNAVAILABLE;
        }
        Instant now = now();
        if (card.getActivatedAt() == null || card.statusAt(now) != DebitCard.Status.ACTIVE) {
            return UNAVAILABLE;
        }
        try {
            var account = accounts.requireReadableAccount(actor, card.getAccountId());
            boolean active = switch (account.status()) {
                case ACTIVE -> true;
                case SUSPENDED -> !now.isBefore(account.suspendedUntil());
                default -> false;
            };
            return active && DebitCardAccess.eligibleType(account.accountType(), policies.getDebitCardPolicy())
                    ? forSession(actor, card.getCvvKeyVersion()) : UNAVAILABLE;
        } catch (ApexBankException unavailable) {
            return UNAVAILABLE;
        }
    }

    Capabilities forCreditDetail(AuthenticatedIdentity actor, CreditCard card) {
        return anyEnabled(card.getCvvKeyVersion()) && card.getActivatedAt() != null
                && card.statusAt(now()) == CreditCard.Status.ACTIVE
                ? forSession(actor, card.getCvvKeyVersion()) : UNAVAILABLE;
    }

    private boolean anyEnabled(int version) {
        return numberEnabled() || cvvEnabled(version);
    }

    private Capabilities forSession(AuthenticatedIdentity actor, int version) {
        return sessions.eligible(actor) ? new Capabilities(numberEnabled(), cvvEnabled(version)) : UNAVAILABLE;
    }

    record Capabilities(boolean numberRevealAvailable, boolean cvvRevealAvailable) {}
}

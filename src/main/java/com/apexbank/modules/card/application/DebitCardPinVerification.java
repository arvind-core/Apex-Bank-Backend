package com.apexbank.modules.card.application;

import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.infrastructure.security.DebitCardPinAttempts;
import com.apexbank.modules.card.infrastructure.security.DebitCardSecurity;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class DebitCardPinVerification {
    private static final Pattern PIN_FORMAT = Pattern.compile("[0-9]{4,12}");

    private final DebitCardAccess access;
    private final BankConfigurationService configuration;
    private final DebitCardSecurity security;
    private final DebitCardPinAttempts attempts;

    /**
     * Authenticates the current PIN for settlement. The caller must
     * invoke this before locking financial rows and keep the transaction open through settlement.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCurrentPin(AuthenticatedIdentity actor, UUID cardId, String currentPin) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Debit card PIN verification requires a writable transaction");
        }
        var locked = access.lock(actor, cardId);
        var policy = configuration.getDebitCardPolicy();
        requireActiveAndUnblocked(locked, policy);
        checkCurrentPin(locked.card(), currentPin, policy);
    }

    void requireActiveAndUnblocked(DebitCardAccess.LockedCard locked, DebitCardPolicy policy) {
        var status = locked.card().statusAt(access.now());
        DebitCardAccess.requireUsable(status);
        if (status != DebitCard.Status.ACTIVE) {
            throw new ApexBankException("CARD_NOT_ACTIVE", HttpStatus.CONFLICT, "Activate the debit card first.");
        }
        DebitCardAccess.requireEligible(locked.account(), policy);
        attempts.requireUnblocked(locked.card().getId(), policy);
    }

    void checkCurrentPin(DebitCard card, String pin, DebitCardPolicy policy) {
        if (card.getPinRevision() == null) {
            throw new ApexBankException("DEBIT_CARD_PIN_NOT_SET", HttpStatus.CONFLICT, "Set up the debit card PIN first.");
        }
        requireNumericPin(pin);
        if (!card.matchesPin(hash -> security.matchesPin(card.getId(), pin, hash))) {
            attempts.rejectIncorrect(card.getId(), policy);
        }
    }

    static void requireNewPin(String pin, int length) {
        requireNumericPin(pin);
        if (pin.length() != length) {
            throw invalidPinFormat();
        }
    }

    private static void requireNumericPin(String pin) {
        if (pin == null || !PIN_FORMAT.matcher(pin).matches()) {
            throw invalidPinFormat();
        }
    }

    private static ApexBankException invalidPinFormat() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Provide a valid numeric PIN string.");
    }
}

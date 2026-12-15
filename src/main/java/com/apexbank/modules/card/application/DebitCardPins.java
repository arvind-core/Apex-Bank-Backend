package com.apexbank.modules.card.application;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.infrastructure.security.DebitCardSecurity;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DebitCardPins {
    private final DebitCardAccess access;
    private final BankConfigurationService configuration;
    private final DebitCardPinVerification verifier;
    private final DebitCardSecurity security;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final TransactionTemplate transaction;

    DebitCardPins(DebitCardAccess access, BankConfigurationService configuration, DebitCardPinVerification verifier,
                  DebitCardSecurity security, ObjectProvider<CustomerAccountOtp> otp, PlatformTransactionManager transactions) {
        this.access = access;
        this.configuration = configuration;
        this.verifier = verifier;
        this.security = security;
        this.otp = otp;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Optional<Challenge> submit(AuthenticatedIdentity actor, UUID cardId, String currentPin, String newPin,
                                      UUID verification, String ip) {
        var pending = transaction.execute(tx -> {
            var locked = access.lock(actor, cardId);
            var policy = configuration.getDebitCardPolicy();
            verifier.requireActiveAndUnblocked(locked, policy);
            DebitCardPinVerification.requireNewPin(newPin, policy.pinLength());

            var card = locked.card();
            var action = action(locked);
            if (action == CardAction.CHANGE_PIN && currentPin == null && verification != null) {
                throw verificationRequired();
            }
            if (action == CardAction.SET_PIN && currentPin != null) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                        "A current PIN is only accepted for a PIN change.");
            }
            var request = RequestFingerprint.builder("DebitCardPinUpdate").uuid("cardId", cardId)
                    .text("operation", action.name()).text("pinIntent", security.pinIntent(cardId, action.name(), newPin))
                    .build();
            String generation = generation(locked, action);
            if (verification != null) {
                verificationService().consumeCardAction(actor, cardId, action, request, generation, verification);
            }
            if (action == CardAction.CHANGE_PIN) {
                verifier.checkCurrentPin(card, currentPin, policy);
            }
            if (verification == null) {
                return new Pending(action, request, generation);
            }

            String protectedPin = security.hashPin(cardId, newPin);
            var now = access.now();
            DebitCardAccess.requireUsable(card.statusAt(now));
            card.setPin(protectedPin, now);
            access.audit(actor, card, action == CardAction.SET_PIN ? "DEBIT_CARD_PIN_SET" : "DEBIT_CARD_PIN_CHANGED");
            return null;
        });
        if (pending == null) {
            return Optional.empty();
        }
        return Optional.of(verificationService().startCardAction(actor, cardId, pending.action(), pending.request(), ip,
                () -> {
                    var locked = access.lock(actor, cardId);
                    verifier.requireActiveAndUnblocked(locked, configuration.getDebitCardPolicy());
                    String current = generation(locked, action(locked));
                    if (!pending.generation().equals(current)) {
                        throw verificationRequired();
                    }
                    return current;
                }));
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID cardId, UUID challengeId, String code, String ip) {
        // SET_PIN and CHANGE_PIN share an OTP purpose, and the generation contains the current action.
        return verificationService().verifyCardAction(actor, cardId, CardAction.SET_PIN, challengeId, code, ip, () -> {
            var locked = access.lock(actor, cardId);
            verifier.requireActiveAndUnblocked(locked, configuration.getDebitCardPolicy());
            return generation(locked, action(locked));
        });
    }

    private static CardAction action(DebitCardAccess.LockedCard locked) {
        return locked.card().getPinRevision() == null ? CardAction.SET_PIN : CardAction.CHANGE_PIN;
    }

    private static String generation(DebitCardAccess.LockedCard locked, CardAction action) {
        return locked.activationGeneration() + ":" + action + ":" + locked.card().getPinRevision();
    }

    private CustomerAccountOtp verificationService() {
        var verification = otp.getIfAvailable();
        if (verification == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Debit card verification is temporarily unavailable.");
        }
        return verification;
    }

    private static ApexBankException verificationRequired() {
        return new ApexBankException("STRONG_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                "Current verification is required for this debit card PIN operation.");
    }

    private record Pending(CardAction action, RequestFingerprint request, String generation) {}
}

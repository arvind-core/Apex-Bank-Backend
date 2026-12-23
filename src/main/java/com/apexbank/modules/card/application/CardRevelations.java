package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.session.CustomerRevealSession;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
@RequiredArgsConstructor
public class CardRevelations {
    private static final int DISPLAY_DURATION_SECONDS = 30;

    private final CustomerAccountOtp otp;
    private final CustomerRevealSession sessions;
    private final DebitCardAccess debitCards;
    private final CreditCards creditCards;
    private final DebitCardSecurity numbers;
    private final CardCvvKeys cvvKeys;
    private final CardRevealAvailability availability;
    private final BankConfigurationService policies;
    private final AuditRecorder audit;
    private final JdbcClient jdbc;
    private final PlatformTransactionManager transactions;

    public Challenge start(AuthenticatedIdentity actor, UUID cardId, Operation operation, UUID requestId, String ip) {
        return otp.startCardReveal(actor, cardId, operation.action, requestId, fingerprint(cardId, operation, requestId),
                ip, () -> lock(actor, cardId, operation).generation());
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID cardId, Operation operation, UUID challengeId,
                            String code, String ip) {
        return otp.verifyCardAction(actor, cardId, operation.action, challengeId, code, ip,
                () -> lock(actor, cardId, operation).generation());
    }

    @Transactional(propagation = Propagation.NEVER)
    public Credential disclose(AuthenticatedIdentity actor, UUID cardId, Operation operation, UUID requestId, UUID challengeId) {
        try {
            return new TransactionTemplate(transactions).execute(tx -> {
                var card = lock(actor, cardId, operation);
                var value = otp.completeCardReveal(actor, cardId, operation.action, requestId,
                        fingerprint(cardId, operation, requestId), card.generation(), challengeId, () -> {
                            Credential prepared = operation.cvv
                                    ? new Cvv(cvvKeys.derive(card.keyVersion(), operation.credit, cardId, card.expiresAt()),
                                            DISPLAY_DURATION_SECONDS)
                                    : new Number(restoreNumber(cardId, card, operation), DISPLAY_DURATION_SECONDS);
                            requireCurrent(actor, card);
                            return prepared;
                        });
                audit.recordActorEvent(actor.userId(), actor.role(), null, operation.auditEvent,
                        operation.credit ? "CREDIT_CARD" : "DEBIT_CARD", cardId.toString());
                return value;
            });
        } catch (ApexBankException rejected) {
            throw rejected;
        } catch (RuntimeException failure) {
            throw unavailable();
        }
    }

    private LockedCard lock(AuthenticatedIdentity actor, UUID cardId, Operation operation) {
        if (actor != null && !"CUSTOMER".equals(actor.role())) {
            throw new ApexBankException("ACCESS_DENIED", HttpStatus.FORBIDDEN, "Access denied.");
        }
        UUID session = sessions.lock(actor);
        LockedCard result;
        if (operation.credit) {
            var card = creditCards.lock(actor, cardId);
            requireActive(card.getActivatedAt() != null && card.getStatus() == CreditCard.Status.ACTIVE);
            result = new LockedCard(card.getCustomerId(), card.getExpiresAt(), card.getCvvKeyVersion(),
                    card.getCustomerId() + ":" + card.getAuthorizationRevision() + ":" + session);
        } else {
            var locked = debitCards.lockForReveal(actor, cardId);
            var card = locked.card();
            requireActive(card.getActivatedAt() != null && card.getStatus() == DebitCard.Status.ACTIVE
                    && locked.account().active() && DebitCardAccess.eligibleType(locked.account().type(), policies.getDebitCardPolicy()));
            result = new LockedCard(card.getAccountId(), card.getExpiresAt(), card.getCvvKeyVersion(),
                    locked.account().customerId() + ":" + card.stateRevision() + ":" + locked.account().lastChangedAt() + ":" + session);
        }
        requireCurrent(actor, result);
        if (operation.cvv ? !availability.cvvEnabled(result.keyVersion()) : !availability.numberEnabled()) {
            throw unavailable();
        }
        return result;
    }

    private void requireCurrent(AuthenticatedIdentity actor, LockedCard card) {
        Instant now = availability.now();
        if (!CustomerRevealSession.unexpired(actor, now)) {
            throw new ApexBankException("CARD_REVEAL_AUTHENTICATION_REQUIRED", HttpStatus.UNAUTHORIZED,
                    "A current customer session is required.");
        }
        requireActive(now.isBefore(card.expiresAt()));
    }

    private String restoreNumber(UUID cardId, LockedCard card, Operation operation) {
        String sql = operation.credit
                ? "SELECT number_ciphertext FROM credit_card WHERE id = :id AND customer_id = :owner"
                : "SELECT number_ciphertext FROM debit_card WHERE id = :id AND account_id = :owner";
        byte[] encrypted = jdbc.sql(sql).param("id", cardId).param("owner", card.encryptionOwner())
                .query(byte[].class).optional().orElseThrow(CardRevelations::unavailable);
        return numbers.restoreNumber(operation.credit ? "credit-card" : "debit-card", cardId, card.encryptionOwner(), encrypted);
    }

    private static RequestFingerprint fingerprint(UUID cardId, Operation operation, UUID attempt) {
        return RequestFingerprint.builder("CustomerCardReveal").uuid("cardId", cardId)
                .text("operation", operation.action.name()).uuid("requestId", attempt).build();
    }

    private static void requireActive(boolean active) {
        if (!active) {
            throw new ApexBankException("CARD_REVEAL_NOT_ALLOWED", HttpStatus.CONFLICT,
                    "Card revelation is unavailable in the current state.");
        }
    }

    static ApexBankException unavailable() {
        return new ApexBankException("CARD_REVEAL_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Card revelation is temporarily unavailable.");
    }

    public enum Operation {
        DEBIT_NUMBER(false, false, CardAction.DEBIT_NUMBER_REVEAL, "DEBIT_CARD_NUMBER_REVEALED"),
        DEBIT_CVV(false, true, CardAction.DEBIT_CVV_REVEAL, "DEBIT_CARD_CVV_REVEALED"),
        CREDIT_NUMBER(true, false, CardAction.CREDIT_NUMBER_REVEAL, "CREDIT_CARD_NUMBER_REVEALED"),
        CREDIT_CVV(true, true, CardAction.CREDIT_CVV_REVEAL, "CREDIT_CARD_CVV_REVEALED");

        private final boolean credit;
        private final boolean cvv;
        private final CardAction action;
        private final String auditEvent;

        Operation(boolean credit, boolean cvv, CardAction action, String auditEvent) {
            this.credit = credit;
            this.cvv = cvv;
            this.action = action;
            this.auditEvent = auditEvent;
        }
    }

    public sealed interface Credential permits Number, Cvv {}

    public record Number(String cardNumber, int displayDurationSeconds) implements Credential {
        @Override
        public String toString() {
            return "CardNumberReveal[REDACTED]";
        }
    }

    public record Cvv(String cvv, int displayDurationSeconds) implements Credential {
        @Override
        public String toString() {
            return "CardCvvReveal[REDACTED]";
        }
    }

    private record LockedCard(UUID encryptionOwner, Instant expiresAt, int keyVersion, String generation) {}
}

package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.infrastructure.security.DebitCardPinAttempts;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.CreditCardPolicy.ActivationVerification;
import com.apexbank.modules.configuration.domain.CreditCardPolicy.Security;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class CreditCards {
    private final AccountAccess accounts;
    private final BankConfigurationService configuration;
    private final DebitCardSecurity security;
    private final DebitCardPinAttempts attempts;
    private final AuditRecorder audit;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final EntityManager records;
    private final Clock clock;
    private final PlatformTransactionManager transactions;
    private final CardRevealAvailability revealAvailability;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<View> list(AuthenticatedIdentity actor) {
        UUID owner = accounts.requireReadableCustomer(actor);
        return records.createQuery("from CreditCard c where c.customerId = :owner order by c.createdAt desc, c.id", CreditCard.class)
                .setParameter("owner", owner).getResultList().stream().map(this::view).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(AuthenticatedIdentity actor, UUID cardId) {
        var card = read(actor, cardId);
        return view(card, now(), revealAvailability.forCreditDetail(actor, card));
    }

    public Result change(AuthenticatedIdentity actor, UUID cardId, Change command, UUID proof, String ip) {
        var preflight = readSnapshot(() -> {
            CreditCard card = read(actor, cardId);
            var policy = configuration.getCreditCardPolicy().security();
            requireActionState(card, command.action(), now());
            return new Checked(card, generation(card, command.action()), policy);
        });
        var policy = preflight.policy();
        if (command.action() == Action.CHANGE_PIN) {
            checkPin(preflight.card(), command.currentPin(), policy);
        }
        String hash = null;
        var binding = RequestFingerprint.builder(command.action().name()).uuid("cardId", cardId);
        if (command.action() == Action.SET_PIN || command.action() == Action.CHANGE_PIN) {
            requirePinFormat(command.newPin(), policy);
            binding.text("pinIntent", security.creditPinIntent(cardId, command.action().name(), command.newPin()));
            if (proof != null) {
                hash = security.hashCreditPin(cardId, command.newPin());
            }
        }
        if (command.action() == Action.CONTROLS) {
            addControl(binding, "online", command.online());
            addControl(binding, "international", command.international());
        }
        RequestFingerprint request = binding.build();
        boolean verificationRequired = command.action() != Action.ACTIVATE
                || policy.activationVerification() == ActivationVerification.EMAIL_OTP;
        if (verificationRequired && proof == null) {
            var challenge = otp().startCardAction(actor, cardId, command.action().proofAction, request, ip, () -> {
                var card = lock(actor, cardId);
                requireActionState(card, command.action(), now());
                return requireGeneration(card, command.action(), preflight.generation());
            });
            return new Pending(challenge);
        }
        final String preparedPinHash = hash;
        return new TransactionTemplate(transactions).execute(tx -> {
            CreditCard card = lock(actor, cardId);
            Instant now = now();
            requireActionState(card, command.action(), now);
            String current = requireGeneration(card, command.action(), preflight.generation());
            var activePolicy = configuration.getCreditCardPolicy().security();
            if (!activePolicy.equals(policy)) {
                throw conflict("CARD_POLICY_CHANGED", "The credit card security policy changed. Retry this action.");
            }
            if (proof != null) {
                otp().consumeCardAction(actor, cardId, command.action().proofAction, request, current, proof);
            }
            switch (command.action()) {
                case ACTIVATE -> card.activate(now);
                case SET_PIN, CHANGE_PIN -> card.setPin(preparedPinHash, now);
                case BLOCK -> card.setBlocked(true, now);
                case UNBLOCK -> card.setBlocked(false, now);
                case CONTROLS -> card.controls(command.online(), command.international(), now);
                default -> throw new IllegalArgumentException("Unsupported credit card state change");
            }
            audit.recordActorEvent(actor.userId(), actor.role(), null, "CREDIT_CARD_" + command.action().name(),
                    "CREDIT_CARD", cardId.toString());
            return new Completed(view(card));
        });
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID cardId, Action action, UUID challengeId, String code, String ip) {
        return otp().verifyCardAction(actor, cardId, action.proofAction, challengeId, code, ip, () -> {
            var card = lock(actor, cardId);
            requireActionState(card, action, now());
            return generation(card, action);
        });
    }

    <T> T readSnapshot(Supplier<T> operation) {
        var snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return snapshot.execute(tx -> operation.get());
    }

    CreditCard read(AuthenticatedIdentity actor, UUID cardId) {
        return findOwned(accounts.requireReadableCustomer(actor), cardId, LockModeType.NONE);
    }

    CreditCard lock(AuthenticatedIdentity actor, UUID cardId) {
        return findOwned(accounts.lockCustomer(actor), cardId, LockModeType.PESSIMISTIC_WRITE);
    }

    private CreditCard findOwned(UUID customerId, UUID cardId, LockModeType lock) {
        return records.createQuery("from CreditCard c where c.id = :card and c.customerId = :owner", CreditCard.class)
                .setParameter("card", cardId).setParameter("owner", customerId).setLockMode(lock)
                .getResultList().stream().findFirst().orElseThrow(() ->
                        new ApexBankException("CARD_NOT_FOUND", HttpStatus.NOT_FOUND, "Credit card not found."));
    }

    void checkPin(CreditCard card, String pin, Security policy) {
        attempts.checkCreditPin(card.getId(), policy);
        if (pin == null || !pin.matches("[0-9]{4,12}")
                || !card.verifyPin(hash -> security.matchesCreditPin(card.getId(), pin, hash))) {
            attempts.rejectIncorrectCreditPin(card.getId(), policy);
        }
    }

    static void requirePinFormat(String pin, Security policy) {
        if (pin == null || !pin.matches("[0-9]{" + policy.pinLength() + "}")) {
            throw new ApexBankException("INVALID_CARD_PIN_FORMAT", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The PIN does not match the configured format.");
        }
    }

    static void requireActionState(CreditCard card, Action action, Instant now) {
        var status = card.statusAt(now);
        if (action == Action.AUTOPAY || action == Action.REPAYMENT || action == Action.CREDIT_SETTLEMENT) {
            if (status == CreditCard.Status.CLOSED) {
                throw conflict("CARD_PERMANENTLY_UNUSABLE", "The credit card is closed.");
            }
            return;
        }
        if (status == CreditCard.Status.EXPIRED) {
            throw conflict("CARD_EXPIRED", "The credit card has expired.");
        }
        if (status == CreditCard.Status.CLOSED) {
            throw conflict("CARD_PERMANENTLY_UNUSABLE", "The credit card is closed.");
        }
        if (action == Action.ACTIVATE) {
            if (status != CreditCard.Status.ISSUED) {
                throw conflict("CARD_ALREADY_ACTIVE", "The credit card has already been activated.");
            }
            return;
        }
        if (action == Action.UNBLOCK) {
            if (status != CreditCard.Status.BLOCKED) {
                throw conflict("CARD_NOT_BLOCKED", "The credit card is not blocked.");
            }
            return;
        }
        if (status == CreditCard.Status.BLOCKED) {
            throw conflict("CARD_BLOCKED", "The credit card is blocked.");
        }
        if (status != CreditCard.Status.ACTIVE) {
            throw conflict("CARD_NOT_ACTIVE", "The credit card is not active.");
        }
        if (action == Action.SET_PIN && card.getPinRevision() != null) {
            throw conflict("CARD_PIN_ALREADY_SET", "Use the authenticated PIN change flow.");
        }
        if ((action == Action.CHANGE_PIN || action == Action.PURCHASE) && card.getPinRevision() == null) {
            throw conflict("CARD_PIN_REQUIRED", "Set the credit card PIN first.");
        }
    }

    static String generation(CreditCard card, Action action) {
        String generation = action.name() + ":" + card.getId() + ":" + card.getAuthorizationRevision();
        return action == Action.LIMIT && card.getLimitReviewRelocationId() != null
                ? generation + ":" + card.getLimitReviewRelocationId() : generation;
    }

    static String requireGeneration(CreditCard card, Action action, String expected) {
        String current = generation(card, action);
        if (!current.equals(expected)) {
            throw conflict("CARD_STATE_CHANGED", "The credit card changed. Retry this action.");
        }
        return current;
    }

    CustomerAccountOtp otp() {
        var service = otp.getIfAvailable();
        if (service == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Credit card verification is temporarily unavailable.");
        }
        return service;
    }

    Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    private static void addControl(RequestFingerprint.Builder binding, String field, Boolean value) {
        if (value == null) {
            binding.absent(field);
        } else {
            binding.bool(field, value);
        }
    }

    private View view(CreditCard card) {
        return view(card, now(), null);
    }

    private static View view(CreditCard card, Instant now, CardRevealAvailability.Capabilities capabilities) {
        return new View(card.getId(), "************" + card.getLastFour(), card.getLastFour(), card.statusAt(now).name(),
                card.getExpiresAt(), card.getCreditLimit(), card.availableCredit(), card.getOutstandingAmount(),
                card.getCreditBalance(), card.isOnlineEnabled(), card.isInternationalEnabled(), card.getAutomaticPaymentAccountId(),
                capabilities == null ? null : capabilities.numberRevealAvailable(),
                capabilities == null ? null : capabilities.cvvRevealAvailable());
    }

    public enum Action {
        ACTIVATE(CardAction.CREDIT_ACTIVATE),
        SET_PIN(CardAction.CREDIT_SET_PIN),
        CHANGE_PIN(CardAction.CREDIT_CHANGE_PIN),
        BLOCK(CardAction.CREDIT_BLOCK),
        UNBLOCK(CardAction.CREDIT_UNBLOCK),
        CONTROLS(CardAction.CREDIT_CONTROLS),
        PURCHASE(CardAction.CREDIT_PURCHASE),
        LIMIT(CardAction.CREDIT_LIMIT),
        AUTOPAY(CardAction.CREDIT_AUTOPAY),
        REPAYMENT(CardAction.CREDIT_REPAYMENT),
        CREDIT_SETTLEMENT(CardAction.CREDIT_SETTLEMENT);

        final CardAction proofAction;

        Action(CardAction proofAction) {
            this.proofAction = proofAction;
        }
    }

    public record Change(Action action, String currentPin, String newPin, Boolean online, Boolean international) {
        @Override
        public String toString() {
            return "CreditCardChange[REDACTED]";
        }
    }

    private record Checked(CreditCard card, String generation, Security policy) {}

    public record View(UUID cardId, String maskedCardNumber, String lastFour, String status, Instant expiresAt,
                       BigDecimal creditLimit, BigDecimal availableCredit, BigDecimal outstandingAmount,
                       BigDecimal creditBalance, boolean onlineEnabled, boolean internationalEnabled,
                       UUID automaticPaymentAccountId,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Boolean numberRevealAvailable,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Boolean cvvRevealAvailable) {}

    public sealed interface Result permits Pending, Completed {}
    public record Pending(Challenge verification) implements Result {}
    public record Completed(View card) implements Result {}
}

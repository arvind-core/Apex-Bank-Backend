package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.domain.Limits;
import com.apexbank.modules.card.infrastructure.persistence.DebitCardRepository;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.DebitCardPolicy.ActivationVerification;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.finance.application.history.DebitCardPurchaseHistory;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
public class DebitCards {
    private static final String ISSUANCE = "DEBIT_CARD_ISSUANCE";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess accounts;
    private final DebitCardAccess access;
    private final DebitCardRepository cards;
    private final BankConfigurationService configuration;
    private final IdempotencyService idempotency;
    private final DebitCardSecurity security;
    private final DebitCardLifecycle lifecycle;
    private final DebitCardPurchaseHistory history;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final JsonMapper json;
    private final TransactionTemplate transaction;
    private final CardCvvKeys cvvKeys;
    private final CardRevealAvailability revealAvailability;

    DebitCards(AccountAccess accounts, DebitCardAccess access, DebitCardRepository cards,
               BankConfigurationService configuration, IdempotencyService idempotency, DebitCardSecurity security,
               DebitCardLifecycle lifecycle, DebitCardPurchaseHistory history,
               ObjectProvider<CustomerAccountOtp> otp, JsonMapper json, PlatformTransactionManager transactions,
               CardCvvKeys cvvKeys, CardRevealAvailability revealAvailability) {
        this.accounts = accounts;
        this.access = access;
        this.cards = cards;
        this.configuration = configuration;
        this.idempotency = idempotency;
        this.security = security;
        this.lifecycle = lifecycle;
        this.history = history;
        this.otp = otp;
        this.json = json;
        this.cvvKeys = cvvKeys;
        this.revealAvailability = revealAvailability;
        this.transaction = new TransactionTemplate(transactions);
    }

    public DebitCardView issue(AuthenticatedIdentity actor, UUID accountId, String key) {
        var request = RequestFingerprint.builder("DebitCardIssuance").uuid("accountId", accountId).build();
        try {
            var result = transaction.execute(status -> {
                UUID customerId = accounts.lockCustomer(actor);
                var scope = IdempotencyService.Scope.authenticated(actor.userId(), ISSUANCE);
                return idempotency.executeWithSnapshot(scope, key, request, RETENTION,
                        () -> issueNew(actor, customerId, accountId));
            });
            return json.readValue(result.payload(), DebitCardView.class);
        } catch (RuntimeException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException violation) {
                    if ("uk_debit_card_current_account".equals(violation.getConstraintName())) {
                        throw alreadyIssued();
                    }
                    if ("uk_debit_card_number_fingerprint".equals(violation.getConstraintName())) {
                        throw new ApexBankException("DEBIT_CARD_ISSUANCE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                                "Card issuance is temporarily unavailable. Retry this request.");
                    }
                }
            }
            throw failure;
        }
    }

    private Snapshot issueNew(AuthenticatedIdentity actor, UUID customerId, UUID accountId) {
        var account = accounts.lockForDebitCard(customerId, accountId);
        var policy = configuration.getDebitCardPolicy();
        DebitCardAccess.requireEligible(account, policy);
        var now = access.now();
        cards.lockCurrent(accountId).ifPresent(existing -> {
            if (existing.statusAt(now) != DebitCard.Status.EXPIRED) {
                throw alreadyIssued();
            }
            lifecycle.expire(actor, account.branchId(), existing, now);
        });
        var card = createCard(accountId, policy, now, null);
        access.audit(actor, card, "DEBIT_CARD_ISSUED");
        return new Snapshot(card.getId(), json.writeValueAsString(DebitCardView.of(card, now)));
    }

    DebitCard createCard(UUID accountId, DebitCardPolicy policy, Instant now, DebitCard replaced) {
        UUID id = UUID.randomUUID();
        var number = security.generateNumber(id, accountId);
        var limits = new Limits(new Money(policy.domesticTransaction().defaultAmount()),
                new Money(policy.domesticMonthly().defaultAmount()), new Money(policy.internationalTransaction().defaultAmount()),
                new Money(policy.internationalMonthly().defaultAmount()));
        Instant expiresAt = now.plus(Duration.ofDays(policy.expiryDays()));
        var card = replaced == null
                ? DebitCard.issue(id, accountId, number.ciphertext(), number.fingerprint(), number.lastFour(), expiresAt, limits, now, cvvKeys.issuanceVersion())
                : DebitCard.replace(replaced, id, number.ciphertext(), number.fingerprint(), number.lastFour(), expiresAt, limits, now, cvvKeys.issuanceVersion());
        return cards.saveAndFlush(card);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<DebitCardView> list(AuthenticatedIdentity actor) {
        UUID customerId = accounts.requireReadableCustomer(actor);
        var now = access.now();
        return cards.findOwned(customerId).stream().map(card -> DebitCardView.of(card, now)).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DebitCardView get(AuthenticatedIdentity actor, UUID cardId) {
        UUID customerId = accounts.requireReadableCustomer(actor);
        var card = cards.findOwned(customerId, cardId).orElseThrow(DebitCardAccess::notFound);
        var now = access.now();
        var capabilities = revealAvailability.forDebitDetail(actor, card);
        return DebitCardView.of(card, now, history.monthlyUsage(card.getAccountId(), now), capabilities);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DebitCardPurchaseHistory.Page transactions(AuthenticatedIdentity actor, UUID cardId,
                                                      DebitCardPurchaseHistory.Query query) {
        UUID customerId = accounts.requireReadableCustomer(actor);
        cards.findOwnedAccountId(customerId, cardId).orElseThrow(DebitCardAccess::notFound);
        return history.list(cardId, query);
    }

    public Activation activate(AuthenticatedIdentity actor, UUID cardId, UUID verification, String ip) {
        var request = activationRequest(cardId);
        var result = transaction.execute(status -> {
            var locked = access.lock(actor, cardId);
            var card = locked.card();
            var now = access.now();
            var state = card.statusAt(now);
            DebitCardAccess.requireUsable(state);
            var policy = configuration.getDebitCardPolicy();
            DebitCardAccess.requireEligible(locked.account(), policy);
            if (state == DebitCard.Status.ACTIVE) {
                return new Activated(DebitCardView.of(card, now));
            }
            if (verification == null && policy.activationVerification() == ActivationVerification.EMAIL_OTP) {
                return null;
            }
            if (verification != null) {
                verificationService().consumeCardAction(actor, cardId, CardAction.ACTIVATE, request,
                        locked.activationGeneration(), verification);
            }
            // A long verification or lock wait must not allow activation past expiry.
            now = access.now();
            DebitCardAccess.requireUsable(card.statusAt(now));
            card.activate(now);
            access.audit(actor, card, "DEBIT_CARD_ACTIVATED");
            return new Activated(DebitCardView.of(card, now));
        });
        if (result != null) {
            return result;
        }
        try {
            return new PendingActivation(verificationService().startCardAction(actor, cardId, CardAction.ACTIVATE, request, ip,
                    () -> activationGeneration(actor, cardId)));
        } catch (ApexBankException changed) {
            if ("CARD_ALREADY_ACTIVE".equals(changed.getErrorCode())) {
                return transaction.execute(status -> {
                    var locked = access.lock(actor, cardId);
                    var now = access.now();
                    DebitCardAccess.requireUsable(locked.card().statusAt(now));
                    DebitCardAccess.requireEligible(locked.account(), configuration.getDebitCardPolicy());
                    return new Activated(DebitCardView.of(locked.card(), now));
                });
            }
            throw changed;
        }
    }

    public Challenge verifyActivation(AuthenticatedIdentity actor, UUID cardId, UUID challengeId, String code, String ip) {
        return verificationService().verifyCardAction(actor, cardId, CardAction.ACTIVATE, challengeId, code, ip,
                () -> activationGeneration(actor, cardId));
    }

    private String activationGeneration(AuthenticatedIdentity actor, UUID cardId) {
        var locked = access.lock(actor, cardId);
        var state = locked.card().statusAt(access.now());
        DebitCardAccess.requireUsable(state);
        if (state != DebitCard.Status.ISSUED) {
            throw new ApexBankException("CARD_ALREADY_ACTIVE", HttpStatus.CONFLICT, "The debit card is already active.");
        }
        DebitCardAccess.requireEligible(locked.account(), configuration.getDebitCardPolicy());
        return locked.activationGeneration();
    }

    private CustomerAccountOtp verificationService() {
        var verification = otp.getIfAvailable();
        if (verification == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Debit card verification is temporarily unavailable.");
        }
        return verification;
    }

    private static RequestFingerprint activationRequest(UUID cardId) {
        return RequestFingerprint.builder("DebitCardActivation").uuid("cardId", cardId).build();
    }

    private static ApexBankException alreadyIssued() {
        return new ApexBankException("CARD_ALREADY_ISSUED", HttpStatus.CONFLICT,
                "The account already has a current debit card.");
    }

    public sealed interface Activation permits Activated, PendingActivation {}
    public record Activated(DebitCardView card) implements Activation {}
    public record PendingActivation(Challenge challenge) implements Activation {}
}

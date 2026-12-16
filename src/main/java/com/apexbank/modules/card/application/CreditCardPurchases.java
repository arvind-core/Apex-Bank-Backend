package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.finance.application.central.CreditCardPurchasePosting;
import com.apexbank.modules.finance.application.history.CreditCardPurchaseHistory;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.application.CreditCards.Action.PURCHASE;

@Service
@RequiredArgsConstructor
public class CreditCardPurchases {
    private static final String OPERATION = "CREDIT_CARD_PURCHASE";
    private static final String INSUFFICIENT_CREDIT = "INSUFFICIENT_AVAILABLE_CREDIT";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final CreditCards cards;
    private final BankConfigurationService configuration;
    private final CreditCardPurchasePosting posting;
    private final CreditCardPurchaseHistory history;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final EntityManager records;
    private final JsonMapper json;
    private final PlatformTransactionManager transactions;

    public Result purchase(AuthenticatedIdentity actor, UUID cardId, Purchase purchase, String pin, UUID proof,
                           String key, String ip) {
        String keyDigest = IdempotencyService.digestKey(key);
        var fingerprint = RequestFingerprint.builder(OPERATION).uuid("cardId", cardId)
                .decimal("amount", purchase.amount().value()).text("merchantName", purchase.merchantName())
                .text("merchantCategory", purchase.merchantCategory()).bool("international", purchase.international())
                .bool("online", purchase.online()).build();
        var scope = Scope.authenticated(actor.userId(), OPERATION);
        var transaction = new TransactionTemplate(transactions);
        var replay = transaction.execute(tx -> {
            cards.lock(actor, cardId);
            return idempotency.replaySnapshot(scope, key, fingerprint);
        });
        if (replay.isPresent()) {
            return completed(replay.get());
        }

        var checked = cards.readSnapshot(() -> {
            var card = cards.read(actor, cardId);
            validate(card, purchase, cards.now());
            return new Checked(card, configuration.getCreditCardPolicy());
        });
        cards.checkPin(checked.card(), pin, checked.policy().security());
        String generation = CreditCards.generation(checked.card(), PURCHASE);
        BigDecimal rate = feeRate(purchase, checked.policy());
        var binding = RequestFingerprint.builder("CreditCardPurchaseProof")
                .text("purchase", fingerprint.digest()).text("submission", keyDigest).decimal("feeRate", rate).build();
        if (proof == null && checked.policy().security().requirePurchaseOtp()) {
            return new Pending(cards.otp().startCardAction(actor, cardId, PURCHASE.proofAction, binding, ip, () -> {
                var card = cards.lock(actor, cardId);
                validate(card, purchase, cards.now());
                return CreditCards.requireGeneration(card, PURCHASE, generation);
            }));
        }
        var result = transaction.execute(tx -> {
            var card = cards.lock(actor, cardId);
            var retained = idempotency.replaySnapshot(scope, key, fingerprint);
            if (retained.isPresent()) {
                return retained.get();
            }
            var current = configuration.getCreditCardPolicy();
            if (!current.security().equals(checked.policy().security()) || feeRate(purchase, current).compareTo(rate) != 0) {
                throw CreditCards.conflict("CARD_POLICY_CHANGED", "The credit card purchase policy changed. Retry the purchase.");
            }
            validate(card, purchase, cards.now());
            CreditCards.requireGeneration(card, PURCHASE, generation);
            return idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION,
                    () -> settle(actor, card, purchase, rate, proof, binding, generation));
        });
        return completed(result);
    }

    private Snapshot settle(AuthenticatedIdentity actor, CreditCard card, Purchase purchase, BigDecimal rate,
                            UUID proof, RequestFingerprint binding, String generation) {
        var cycle = records.createQuery("from CreditCardBillingCycle c where c.creditCardId = :card and c.status = OPEN",
                CreditCardBillingCycle.class).setParameter("card", card.getId()).setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultList().stream().findFirst().orElseThrow(CreditCardPurchases::billingUnavailable);
        if (!cycle.acceptsPurchases(cards.now())) {
            throw billingUnavailable();
        }
        Money fee = new Money(purchase.amount().value().multiply(rate).movePointLeft(2).setScale(2, RoundingMode.HALF_UP));
        Money total;
        try {
            total = purchase.amount().add(fee);
        } catch (IllegalArgumentException overflow) {
            throw new ApexBankException("AMOUNT_LIMIT_EXCEEDED", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The combined amount and fee exceed the permitted precision.");
        }
        Money creditApplied = card.creditAppliedTo(total);
        var instruction = new CreditCardPurchasePosting.Instruction(card.getCustomerId(), card.getId(), cycle.getId(),
                "************" + card.getLastFour(), purchase.amount(), fee, rate, creditApplied, purchase.merchantName(),
                purchase.merchantCategory(), purchase.international(), purchase.online());
        if (proof != null) {
            cards.otp().consumeCardAction(actor, card.getId(), PURCHASE.proofAction, binding, generation, proof);
        }
        boolean approved = card.availableCredit().compareTo(total.value()) >= 0;
        var event = approved ? posting.post(instruction, (charge, postedAt) -> {
            validate(card, purchase, postedAt);
            if (!cycle.acceptsPurchases(postedAt)) {
                throw billingUnavailable();
            }
            card.postPurchase(charge, creditApplied, postedAt);
            cycle.postPurchase(purchase.amount(), fee, creditApplied, postedAt);
        }) : posting.reject(instruction, INSUFFICIENT_CREDIT);
        audit.recordActorEvent(actor.userId(), actor.role(), null,
                approved ? "CREDIT_CARD_PURCHASE_POSTED" : "CREDIT_CARD_PURCHASE_DECLINED",
                "FINANCIAL_TRANSACTION", event.transactionId().toString());
        var receipt = new Receipt(event.reference(), approved ? "SUCCESS" : "FAILED", card.getId(), cycle.getId(),
                purchase.amount().value(), approved ? fee.value() : Money.ZERO.value(), rate,
                approved ? creditApplied.value() : Money.ZERO.value(), card.getOutstandingAmount(), card.availableCredit(),
                purchase.merchantName(), purchase.merchantCategory(), purchase.international(), purchase.online(),
                "CREDIT_CARD", event.postedAt());
        return new Snapshot(event.transactionId(), json.writeValueAsString(receipt));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CreditCardPurchaseHistory.Page transactions(AuthenticatedIdentity actor, UUID cardId,
                                                       CreditCardPurchaseHistory.Query query) {
        cards.read(actor, cardId);
        return history.list(cardId, query);
    }

    private Completed completed(Snapshot snapshot) {
        var receipt = json.readValue(snapshot.payload(), Receipt.class);
        if ("FAILED".equals(receipt.status())) {
            throw new ApexBankException(INSUFFICIENT_CREDIT, HttpStatus.UNPROCESSABLE_CONTENT,
                    "The purchase and fee exceed available credit.");
        }
        return new Completed(receipt);
    }

    private static void validate(CreditCard card, Purchase purchase, Instant now) {
        CreditCards.requireActionState(card, PURCHASE, now);
        if (purchase.online() && !card.isOnlineEnabled()) {
            throw CreditCards.conflict("CARD_ONLINE_DISABLED", "Online purchases are disabled for this credit card.");
        }
        if (purchase.international() && !card.isInternationalEnabled()) {
            throw CreditCards.conflict("CARD_INTERNATIONAL_DISABLED", "International purchases are disabled for this credit card.");
        }
    }

    private static BigDecimal feeRate(Purchase purchase, CreditCardPolicy policy) {
        return purchase.international() ? policy.internationalPurchaseFeeRate() : BigDecimal.ZERO;
    }

    private static ApexBankException billingUnavailable() {
        return CreditCards.conflict("CREDIT_CARD_BILLING_UNAVAILABLE",
                "The credit card has no current open billing cycle.");
    }

    public record Purchase(Money amount, String merchantName, String merchantCategory, boolean international, boolean online) {
        public Purchase {
            if (amount == null || amount.value().signum() <= 0 || merchantName == null || merchantName.isBlank()
                    || merchantName.length() > 160 || merchantName.codePoints().anyMatch(Character::isISOControl)
                    || merchantCategory == null || !merchantCategory.matches("[A-Z][A-Z0-9_]{0,39}")) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid credit card purchase.");
            }
            merchantName = merchantName.strip();
        }
    }

    private record Checked(CreditCard card, CreditCardPolicy policy) {}

    public sealed interface Result permits Completed, Pending {}
    public record Completed(Receipt purchase) implements Result {}
    public record Pending(Challenge verification) implements Result {}
    public record Receipt(String transactionReference, String status, UUID cardId, UUID billingCycleId,
                          BigDecimal amount, BigDecimal feeAmount, BigDecimal appliedFeeRate,
                          BigDecimal creditBalanceAppliedAmount, BigDecimal outstandingAmount, BigDecimal availableCredit,
                          String merchantName, String merchantCategory, boolean isInternational, boolean onlinePurchase,
                          String paymentMethod, Instant transactionAt) {}
}

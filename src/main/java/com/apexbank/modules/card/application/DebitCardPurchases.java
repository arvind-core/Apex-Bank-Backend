package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.application.DebitCardAccess.LockedCard;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.finance.application.central.DebitCardPurchasePosting;
import com.apexbank.modules.finance.application.history.DebitCardPurchaseHistory;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.auth.application.otp.CustomerAccountOtp.CardAction.PURCHASE;

@Service
public class DebitCardPurchases {
    private static final String OPERATION = "DEBIT_CARD_PURCHASE";
    private static final Duration RETENTION = Duration.ofDays(1);
    private static final Pattern CATEGORY = Pattern.compile("[A-Z][A-Z0-9_]{0,39}");

    private final DebitCardAccess access;
    private final AccountAccess accounts;
    private final BankConfigurationService configuration;
    private final DebitCardPinVerification pins;
    private final DebitCardPurchasePosting posting;
    private final DebitCardPurchaseHistory history;
    private final AuditRecorder audit;
    private final IdempotencyService idempotency;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final JsonMapper json;
    private final TransactionTemplate transaction;

    DebitCardPurchases(DebitCardAccess access, AccountAccess accounts, BankConfigurationService configuration,
                       DebitCardPinVerification pins, DebitCardPurchasePosting posting, DebitCardPurchaseHistory history,
                       AuditRecorder audit, IdempotencyService idempotency, ObjectProvider<CustomerAccountOtp> otp,
                       JsonMapper json, PlatformTransactionManager transactions) {
        this.access = access;
        this.accounts = accounts;
        this.configuration = configuration;
        this.pins = pins;
        this.posting = posting;
        this.history = history;
        this.audit = audit;
        this.idempotency = idempotency;
        this.otp = otp;
        this.json = json;
        this.transaction = new TransactionTemplate(transactions);
    }

    public Result purchase(AuthenticatedIdentity actor, UUID cardId, Purchase purchase, String pin, UUID proof,
                           String key, String ip) {
        String keyDigest = IdempotencyService.digestKey(key);
        var fingerprint = RequestFingerprint.builder(OPERATION).uuid("cardId", cardId)
                .decimal("amount", purchase.amount().value()).text("merchantName", purchase.merchantName())
                .text("merchantCategory", purchase.merchantCategory()).bool("international", purchase.international())
                .bool("online", purchase.online()).build();
        var scope = Scope.authenticated(actor.userId(), OPERATION);
        Attempt result = transaction.execute(tx -> {
            var locked = access.lock(actor, cardId);
            var replay = idempotency.replaySnapshot(scope, key, fingerprint);
            if (replay.isPresent()) {
                return completed(replay.get());
            }

            var policy = configuration.getDebitCardPolicy();
            validate(locked, policy, purchase);
            pins.checkCurrentPin(locked.card(), pin, policy);
            var rate = purchase.international() ? policy.internationalPurchaseFeeRate() : BigDecimal.ZERO;
            var proofBinding = RequestFingerprint.builder("DebitCardPurchaseProof")
                    .text("purchase", fingerprint.digest()).text("submission", keyDigest).decimal("feeRate", rate).build();
            if (proof == null && policy.requirePurchaseOtp()) {
                return new AwaitingProof(generation(locked), proofBinding);
            }
            return completed(idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION,
                    () -> settle(actor, locked, policy, purchase, rate, proof, proofBinding)));
        });
        return switch (result) {
            case Completed completed -> completed;
            case AwaitingProof pending -> new VerificationRequired(verification().startCardAction(actor, cardId,
                    PURCHASE, pending.binding(), ip, () -> {
                        String current = currentGeneration(actor, cardId);
                        if (!pending.generation().equals(current)) {
                            throw conflict("CARD_STATE_CHANGED", "The debit card changed. Retry the purchase.");
                        }
                        return current;
                    }));
        };
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID card, UUID challenge, String code, String ip) {
        return verification().verifyCardAction(actor, card, PURCHASE, challenge, code, ip,
                () -> currentGeneration(actor, card));
    }

    private Snapshot settle(AuthenticatedIdentity actor, LockedCard locked, DebitCardPolicy policy, Purchase purchase,
                            BigDecimal rate, UUID proof, RequestFingerprint binding) {
        var card = locked.card();
        var account = locked.account();
        Money fee = new Money(purchase.amount().value().multiply(rate).movePointLeft(2).setScale(2, RoundingMode.HALF_UP));
        var result = posting.post(new DebitCardPurchasePosting.Instruction(card.getAccountId(), account.branchId(),
                account.number(), account.balance(), card.getId(), "************" + card.getLastFour(), purchase.amount(),
                fee, rate, purchase.merchantName(), purchase.merchantCategory(), purchase.international(), purchase.online()),
                (total, postedAt) -> {
                    DebitCardAccess.requireUsable(card.statusAt(postedAt));
                    var limits = card.limits();
                    var monthly = purchase.international() ? limits.internationalMonthly() : limits.domesticMonthly();
                    var usage = history.monthlyUsage(card.getAccountId(), postedAt).forPurchase(purchase.international());
                    if (usage.add(purchase.amount().value()).compareTo(monthly.value()) > 0) {
                        throw conflict("CARD_MONTHLY_LIMIT_EXCEEDED", "The purchase exceeds the card's monthly limit.");
                    }
                    if (proof != null) {
                        verification().consumeCardAction(actor, card.getId(), PURCHASE, binding, generation(locked), proof);
                    }
                    accounts.debitCardPurchase(account.customerId(), card.getAccountId(), total, postedAt);
                });
        audit.recordActorEvent(actor.userId(), actor.role(), account.branchId(), "DEBIT_CARD_PURCHASE_POSTED",
                "FINANCIAL_TRANSACTION", result.transactionId().toString());
        var receipt = new Receipt(result.reference(), "SUCCESS", card.getId(), card.getAccountId(),
                purchase.amount().value(), fee.value(), rate, purchase.amount().add(fee).value(),
                result.remainingBalance().value(), purchase.merchantName(), purchase.merchantCategory(),
                purchase.international(), purchase.online(), result.postedAt());
        return new Snapshot(result.transactionId(), json.writeValueAsString(receipt));
    }

    private void validate(LockedCard locked, DebitCardPolicy policy, Purchase purchase) {
        pins.requireActiveAndUnblocked(locked, policy);
        var card = locked.card();
        if (purchase.online() && !card.isOnlineEnabled()) {
            throw conflict("CARD_ONLINE_DISABLED", "Online purchases are disabled for this card.");
        }
        if (purchase.international() && !card.isInternationalEnabled()) {
            throw conflict("CARD_INTERNATIONAL_DISABLED", "International purchases are disabled for this card.");
        }
        var limits = card.limits();
        var perTransaction = purchase.international() ? limits.internationalTransaction() : limits.domesticTransaction();
        if (purchase.amount().value().compareTo(perTransaction.value()) > 0) {
            throw conflict("CARD_TRANSACTION_LIMIT_EXCEEDED", "The purchase exceeds the card's per-transaction limit.");
        }
    }

    private String currentGeneration(AuthenticatedIdentity actor, UUID cardId) {
        var locked = access.lock(actor, cardId);
        pins.requireActiveAndUnblocked(locked, configuration.getDebitCardPolicy());
        return generation(locked);
    }

    private static String generation(LockedCard locked) {
        return PURCHASE.name() + ":" + locked.card().getId() + ":" + locked.card().stateRevision();
    }

    private Completed completed(Snapshot snapshot) {
        return new Completed(json.readValue(snapshot.payload(), Receipt.class));
    }

    private CustomerAccountOtp verification() {
        var service = otp.getIfAvailable();
        if (service == null) {
            throw new ApexBankException("OTP_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Debit card verification is temporarily unavailable.");
        }
        return service;
    }

    private static ApexBankException conflict(String code, String message) {
        return new ApexBankException(code, HttpStatus.CONFLICT, message);
    }

    private static ApexBankException invalidPurchase() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid debit card purchase.");
    }

    public record Purchase(Money amount, String merchantName, String merchantCategory, boolean international, boolean online) {
        public static Purchase from(BigDecimal amount, String merchant, String category, boolean international, boolean online) {
            if (merchant.isBlank() || merchant.length() > 160 || merchant.codePoints().anyMatch(code ->
                    Character.isISOControl(code) || (code >= Character.MIN_SURROGATE && code <= Character.MAX_SURROGATE))
                    || !CATEGORY.matcher(category).matches()) {
                throw invalidPurchase();
            }
            try {
                return new Purchase(Money.positive(amount), merchant.strip(), category, international, online);
            } catch (IllegalArgumentException invalidAmount) {
                throw invalidPurchase();
            }
        }
    }

    public sealed interface Result permits Completed, VerificationRequired {}
    public record Completed(Receipt receipt) implements Result, Attempt {}
    public record VerificationRequired(Challenge challenge) implements Result {}
    private sealed interface Attempt permits Completed, AwaitingProof {}
    private record AwaitingProof(String generation, RequestFingerprint binding) implements Attempt {}

    public record Receipt(String transactionReference, String status, UUID cardId, UUID accountId, BigDecimal amount,
                          BigDecimal feeAmount, BigDecimal appliedFeeRate, BigDecimal totalDebit, BigDecimal balanceAfter,
                          String merchantName, String merchantCategory, boolean isInternational, boolean onlinePurchase,
                          Instant transactionAt) {}
}

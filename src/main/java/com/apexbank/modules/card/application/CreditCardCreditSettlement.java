package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.query.AccountAccess.PaymentSource;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.finance.application.central.CreditCardSettlementPosting;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.application.CreditCards.Action.CREDIT_SETTLEMENT;

@Service
@RequiredArgsConstructor
public class CreditCardCreditSettlement {
    private static final String OPERATION = "CREDIT_CARD_CREDIT_SETTLEMENT";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess accounts;
    private final CreditCards cards;
    private final CreditCardBilling billing;
    private final CreditCardSettlementPosting posting;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final PlatformTransactionManager transactions;
    private final JsonMapper json;

    public Result settle(AuthenticatedIdentity actor, UUID cardId, UUID destinationId, Money amount,
                         String key, UUID proof, String ip) {
        var fingerprint = RequestFingerprint.builder(OPERATION).uuid("card", cardId).uuid("destination", destinationId)
                .decimal("amount", Money.positive(amount.value()).value()).build();
        var binding = RequestFingerprint.builder("CreditCardCreditSettlementProof").text("settlement", fingerprint.digest())
                .text("key", IdempotencyService.digestKey(key)).build();
        var scope = Scope.authenticated(actor.userId(), OPERATION);
        var snapshot = new TransactionTemplate(transactions).execute(tx -> {
            var destination = accounts.lockCreditCardPaymentSource(accounts.lockCustomer(actor), destinationId);
            var card = cards.lock(actor, cardId);
            var replay = idempotency.replaySnapshot(scope, key, fingerprint);
            if (replay.isPresent()) {
                return replay.get();
            }
            requireEligible(card, destination, amount);
            if (proof == null) {
                return null;
            }
            return idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION, () -> {
                cards.otp().consumeCardAction(actor, cardId, CREDIT_SETTLEMENT.proofAction, binding,
                        CreditCards.generation(card, CREDIT_SETTLEMENT), proof);
                return post(actor, card, destination, amount);
            });
        });
        if (snapshot != null) {
            return new Completed(json.readValue(snapshot.payload(), Receipt.class));
        }
        return new Pending(cards.otp().startCardAction(actor, cardId, CREDIT_SETTLEMENT.proofAction, binding, ip, () -> {
            var destination = accounts.lockCreditCardPaymentSource(accounts.lockCustomer(actor), destinationId);
            var card = cards.lock(actor, cardId);
            requireEligible(card, destination, amount);
            return CreditCards.generation(card, CREDIT_SETTLEMENT);
        }));
    }

    private void requireEligible(CreditCard card, PaymentSource destination, Money amount) {
        var now = cards.now();
        CreditCards.requireActionState(card, CREDIT_SETTLEMENT, now);
        if (!destination.active()) {
            throw CreditCards.conflict("INVALID_SETTLEMENT_ACCOUNT", "Settlement requires an eligible active account.");
        }
        if (card.getOutstandingAmount().signum() != 0 || billing.hasUnsettledObligations(card.getId(), now)) {
            throw CreditCards.conflict("CREDIT_CARD_OBLIGATION_OUTSTANDING", "Settle outstanding obligations before withdrawing credit.");
        }
        if (card.getCreditBalance().compareTo(amount.value()) != 0) {
            throw CreditCards.conflict("CREDIT_CARD_SETTLEMENT_BALANCE_CHANGED", "The amount must match the current positive credit balance.");
        }
    }

    private Snapshot post(AuthenticatedIdentity actor, CreditCard card, PaymentSource destination, Money amount) {
        var account = new CreditCardSettlementPosting.Source(destination.id(), destination.branchId(), destination.number(), destination.balance());
        var event = posting.settleBalance(CreditCardBilling.financeCard(card), account, amount, effects -> {
            accounts.creditCardBalanceSettlement(destination, amount, effects.time());
            card.settleCreditBalance(amount, effects.time());
        });
        audit.recordActorEvent(actor.userId(), actor.role(), destination.branchId(), OPERATION + "_POSTED",
                "FINANCIAL_TRANSACTION", event.id().toString());
        return new Snapshot(event.id(), json.writeValueAsString(new Receipt(event.reference(), destination.id(), amount.value(), event.time())));
    }

    public sealed interface Result permits Pending, Completed {}
    public record Pending(Challenge verification) implements Result {}
    public record Completed(Receipt receipt) implements Result {}
    public record Receipt(String transactionReference, UUID destinationAccountId, BigDecimal amount, Instant settledAt) {}
}

package com.apexbank.modules.card.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.query.AccountAccess.PaymentSource;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.application.AuditState;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.domain.CreditCardBillingCycle.AutomaticPaymentOutcome;
import com.apexbank.modules.finance.application.central.CreditCardSettlementPosting;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class CreditCardPayments {
    private static final Duration RETENTION = Duration.ofDays(1);
    private final CreditCards cards;
    private final CreditCardBilling billing;
    private final BankConfigurationService configuration;
    private final AccountAccess accounts;
    private final CreditCardSettlementPosting posting;
    private final IdempotencyService idempotency;
    private final EntityManager records;
    private final JdbcClient jdbc;
    private final AuditRecorder audit;
    private final PlatformTransactionManager transactions;
    private final JsonMapper json;

    public PaymentResult pay(AuthenticatedIdentity actor, UUID cardId, UUID accountId, Money amount, String remark,
                             String key, UUID proof, String ip) {
        var request = RequestFingerprint.builder("CreditCardPayment").uuid("card", cardId).uuid("source", accountId)
                .decimal("amount", Money.positive(amount.value()).value());
        var fingerprint = (remark == null ? request.absent("remark") : request.text("remark", remark)).build();
        var binding = RequestFingerprint.builder("CreditCardRepaymentProof").text("payment", fingerprint.digest())
                .text("key", IdempotencyService.digestKey(key)).build();
        var action = CreditCards.Action.REPAYMENT;
        var scope = Scope.authenticated(actor.userId(), "CREDIT_CARD_PAYMENT");
        var transaction = new TransactionTemplate(transactions);
        var snapshot = transaction.execute(tx -> {
            var account = accounts.lockCreditCardPaymentSource(accounts.lockCustomer(actor), accountId);
            var card = cards.lock(actor, cardId);
            var retained = idempotency.replaySnapshot(scope, key, fingerprint);
            if (retained.isPresent()) {
                return retained.get();
            }
            if (configuration.getCreditCardPolicy().security().requirePaymentOtp() && proof == null) {
                return null;
            }
            return idempotency.executeWithSnapshot(scope, key, fingerprint, RETENTION, () -> {
                if (proof != null) {
                    cards.otp().consumeCardAction(actor, cardId, action.proofAction, binding,
                            CreditCards.generation(card, action), proof);
                }
                return manual(actor, card, account, amount, remark);
            });
        });
        if (snapshot == null) {
            var challenge = cards.otp().startCardAction(actor, cardId, action.proofAction, binding, ip, () -> {
                var account = accounts.lockCreditCardPaymentSource(accounts.lockCustomer(actor), accountId);
                if (!account.active()) {
                    throw CreditCards.conflict("INVALID_PAYMENT_ACCOUNT", "The account cannot make credit card payments.");
                }
                var card = cards.lock(actor, cardId);
                CreditCards.requireActionState(card, action, cards.now());
                return CreditCards.generation(card, action);
            });
            return new Pending(challenge);
        }
        var receipt = json.readValue(snapshot.payload(), Receipt.class);
        if ("FAILED".equals(receipt.status())) {
            throw CreditCards.conflict("INSUFFICIENT_FUNDS", "The source account cannot cover the credit card payment.");
        }
        return new Completed(receipt);
    }

    private Snapshot manual(AuthenticatedIdentity actor, CreditCard card, PaymentSource source, Money amount, String remark) {
        if (!source.active() || card.getStatus() == CreditCard.Status.CLOSED) {
            throw CreditCards.conflict("INVALID_PAYMENT_ACCOUNT", "The account or credit card is unavailable for payment.");
        }
        billing.ensureCurrentOpen(card, cards.now());
        var cycles = billing.lockCollectible(card.getId(), false);
        BigDecimal collectible = cycles.stream().map(cycle -> cycle.collectible().value()).reduce(BigDecimal.ZERO, BigDecimal::add);
        if (collectible.compareTo(amount.value()) < 0 || card.getOutstandingAmount().compareTo(amount.value()) < 0) {
            throw new ApexBankException("PAYMENT_EXCEEDS_OUTSTANDING", HttpStatus.UNPROCESSABLE_CONTENT,
                    "The payment exceeds remaining billed obligations.");
        }
        String failure = source.balance().value().compareTo(amount.value()) < 0 ? "INSUFFICIENT_FUNDS" : null;
        var allocations = new ArrayList<CreditCardBilling.Allocation>();
        var result = repay(card, null, source, amount, false, remark, failure, cycles, allocations);
        audit.recordActorEvent(actor.userId(), actor.role(), source.branchId(),
                failure == null ? "CREDIT_CARD_PAYMENT_POSTED" : "CREDIT_CARD_PAYMENT_DECLINED",
                "FINANCIAL_TRANSACTION", result.id().toString());
        var receipt = new Receipt(result.reference(), source.id(), amount.value(), card.getOutstandingAmount(),
                failure == null ? "SUCCESS" : "FAILED", result.time(), allocations);
        return new Snapshot(result.id(), json.writeValueAsString(receipt));
    }

    @Transactional
    public void automatic(UUID cardId, UUID cycleId) {
        var observed = jdbc.sql("SELECT customer_id, automatic_payment_account_id FROM credit_card WHERE id = :card")
                .param("card", cardId).query((row, index) ->
                        new SourceLink(row.getObject("customer_id", UUID.class),
                                row.getObject("automatic_payment_account_id", UUID.class))).optional();
        if (observed.isEmpty()) {
            return;
        }
        var link = observed.get();
        PaymentSource source = link.account() == null ? null : accounts.lockCreditCardPaymentSource(link.owner(), link.account());
        var card = records.find(CreditCard.class, cardId, LockModeType.PESSIMISTIC_WRITE);
        if (card == null || card.getStatus() == CreditCard.Status.CLOSED) {
            return;
        }
        if (!java.util.Objects.equals(card.getAutomaticPaymentAccountId(), link.account())) {
            throw CreditCards.conflict("AUTOMATIC_PAYMENT_ACCOUNT_CHANGED", "The automatic payment source changed.");
        }
        var cycle = records.find(CreditCardBillingCycle.class, cycleId, LockModeType.PESSIMISTIC_WRITE);
        Instant now = cards.now();
        LocalDate today = LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE);
        if (cycle == null || !cycle.getCreditCardId().equals(cardId) || cycle.getBilledAt() == null
                || cycle.getAutomaticPaymentAttemptedAt() != null || today.isBefore(cycle.getDueDate())) {
            return;
        }
        var amount = cycle.collectible();
        AutomaticPaymentOutcome outcome;
        if (amount.equals(Money.ZERO)) {
            outcome = AutomaticPaymentOutcome.ALREADY_PAID;
        } else if (!now.isBefore(cycle.cutoff())) {
            outcome = AutomaticPaymentOutcome.MISSED_WINDOW;
        } else if (source == null) {
            outcome = AutomaticPaymentOutcome.NO_PAYMENT_ACCOUNT;
        } else if (!source.active()) {
            outcome = AutomaticPaymentOutcome.INVALID_PAYMENT_ACCOUNT;
        } else if (source.balance().value().compareTo(amount.value()) < 0) {
            outcome = AutomaticPaymentOutcome.INSUFFICIENT_FUNDS;
            repay(card, cycleId, source, amount, true, null, outcome.name(), List.of(), new ArrayList<>());
        } else {
            outcome = AutomaticPaymentOutcome.PAID;
            repay(card, cycleId, source, amount, true, null, null, List.of(cycle), new ArrayList<>());
        }
        cycle.recordAutomaticPayment(outcome, now);
        audit.recordSystemEvent("CREDIT_CARD_AUTOMATIC_PAYMENT_" + outcome.name(), "CREDIT_CARD_BILLING_CYCLE",
                cycleId.toString(), null, AuditState.status(outcome.name()), null);
    }

    private CreditCardSettlementPosting.Event repay(CreditCard card, UUID cycle, PaymentSource source, Money amount,
                                                      boolean automatic, String remark, String failure,
                                                      List<CreditCardBillingCycle> cycles,
                                                      List<CreditCardBilling.Allocation> allocations) {
        var account = new CreditCardSettlementPosting.Source(source.id(), source.branchId(), source.number(), source.balance());
        return posting.repay(CreditCardBilling.financeCard(card), cycle, account, amount, automatic, remark, failure, event -> {
            if (automatic && !event.time().isBefore(cycles.getFirst().cutoff())) {
                throw CreditCards.conflict("AUTOMATIC_PAYMENT_WINDOW_ENDED", "The automatic payment window elapsed.");
            }
            accounts.debitCreditCardPayment(source, amount, event.time());
            card.applyRepayment(amount, event.time());
            allocations.addAll(billing.allocate(cycles, amount, event.id(), event.time()));
        });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page history(AuthenticatedIdentity actor, UUID card, LocalDate from, LocalDate to, int page, int size) {
        cards.read(actor, card);
        if (page < 0 || size < 1 || size > 100 || from != null && to != null && from.isAfter(to)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid payment history filters.");
        }
        var params = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("card", card);
        var where = new StringBuilder(" FROM financial_transaction WHERE transaction_type = 'CREDIT_CARD_PAYMENT' AND credit_card_id = :card");
        if (from != null) {
            where.append(" AND transaction_at >= :fromDate");
            params.addValue("fromDate", from.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toOffsetDateTime());
        }
        if (to != null) {
            where.append(" AND transaction_at < :toDate");
            params.addValue("toDate", to.plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toOffsetDateTime());
        }
        long count = jdbc.sql("SELECT count(*)" + where).paramSource(params).query(Long.class).single();
        params.addValue("size", size).addValue("offset", (long) page * size);
        var history = jdbc.sql("""
                SELECT transaction_reference, credit_card_payment_source_id, amount, status, payment_method, transaction_at, failure_reason
                """ + where + " ORDER BY transaction_at DESC, id DESC LIMIT :size OFFSET :offset")
                .paramSource(params).query((row, index) -> new History(row.getString("transaction_reference"),
                        row.getObject("credit_card_payment_source_id", UUID.class), row.getBigDecimal("amount"),
                        row.getString("status"), row.getString("payment_method"),
                        row.getObject("transaction_at", java.time.OffsetDateTime.class).toInstant(), row.getString("failure_reason"))).list();
        return new Page(history, page, size, count);
    }

    public sealed interface PaymentResult permits Pending, Completed {}
    public record Pending(Challenge verification) implements PaymentResult {}
    public record Completed(Receipt receipt) implements PaymentResult {}

    private record SourceLink(UUID owner, UUID account) {}

    public record Receipt(String transactionReference, UUID sourceAccountId, BigDecimal amount, BigDecimal outstandingAmount,
                          String status, Instant transactionAt, List<CreditCardBilling.Allocation> allocations) {}
    public record History(String transactionReference, UUID sourceAccountId, BigDecimal amount, String status,
                          String paymentMethod, Instant transactionAt, String failureCode) {}
    public record Page(List<History> items, int page, int pageSize, long totalElements) {}
}

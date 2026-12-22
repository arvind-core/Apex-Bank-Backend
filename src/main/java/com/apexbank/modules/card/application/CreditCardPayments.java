package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.domain.AuditCommunication;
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
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.apexbank.shared.notification.NotificationType;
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
    public AutomaticRun automatic(UUID cardId, UUID cycleId) {
        var observed = jdbc.sql("""
                SELECT c.customer_id, c.automatic_payment_account_id, cy.due_date
                FROM credit_card c JOIN credit_card_billing_cycle cy ON cy.credit_card_id = c.id
                WHERE c.id = :card AND cy.id = :cycle AND c.status <> 'CLOSED'
                    AND cy.billed_at IS NOT NULL AND cy.automatic_payment_attempted_at IS NULL
                """).param("card", cardId).param("cycle", cycleId).query((row, index) ->
                        new SourceLink(row.getObject("customer_id", UUID.class),
                                row.getObject("automatic_payment_account_id", UUID.class),
                                row.getObject("due_date", LocalDate.class))).optional();
        if (observed.isEmpty()) {
            return AutomaticRun.COMPLETED;
        }
        var link = observed.get();
        var todayAtRead = LocalDate.ofInstant(cards.now(), CreditCardBillingCycle.BUSINESS_ZONE);
        if (todayAtRead.isBefore(link.dueDate())) {
            return AutomaticRun.COMPLETED;
        }
        boolean onDueDate = todayAtRead.equals(link.dueDate());
        PaymentSource source = onDueDate && link.account() != null
                ? accounts.lockCreditCardPaymentSource(link.owner(), link.account()) : null;
        var card = records.find(CreditCard.class, cardId, LockModeType.PESSIMISTIC_WRITE);
        if (card == null || card.getStatus() == CreditCard.Status.CLOSED) {
            return AutomaticRun.COMPLETED;
        }
        var cycle = records.find(CreditCardBillingCycle.class, cycleId, LockModeType.PESSIMISTIC_WRITE);
        Instant now = cards.now();
        LocalDate today = LocalDate.ofInstant(now, CreditCardBillingCycle.BUSINESS_ZONE);
        if (cycle == null || !cycle.getCreditCardId().equals(cardId) || cycle.getBilledAt() == null
                || cycle.getAutomaticPaymentAttemptedAt() != null || today.isBefore(cycle.getDueDate())) {
            return AutomaticRun.COMPLETED;
        }
        var amount = cycle.collectible();
        AutomaticPaymentOutcome outcome;
        if (!now.isBefore(cycle.cutoff())) {
            boolean unpaidAtCutoff = !amount.equals(Money.ZERO) || allocatedAtOrAfterCutoff(cycle);
            outcome = unpaidAtCutoff ? AutomaticPaymentOutcome.MISSED_WINDOW : AutomaticPaymentOutcome.ALREADY_PAID;
        } else if (amount.equals(Money.ZERO)) {
            outcome = AutomaticPaymentOutcome.ALREADY_PAID;
        } else if (!onDueDate || !java.util.Objects.equals(card.getAutomaticPaymentAccountId(), link.account())) {
            return AutomaticRun.DEFERRED;
        } else if (source == null) {
            outcome = AutomaticPaymentOutcome.NO_PAYMENT_ACCOUNT;
        } else if (!source.active()) {
            outcome = AutomaticPaymentOutcome.INVALID_PAYMENT_ACCOUNT;
        } else if (source.balance().value().compareTo(amount.value()) < 0) {
            outcome = AutomaticPaymentOutcome.INSUFFICIENT_FUNDS;
            var declined = repay(card, cycleId, source, amount, true, null, outcome.name(), List.of(), new ArrayList<>());
            requireWithinAutomaticWindow(declined.time(), cycle);
        } else {
            outcome = AutomaticPaymentOutcome.PAID;
            repay(card, cycleId, source, amount, true, null, null, List.of(cycle), new ArrayList<>());
        }
        cycle.recordAutomaticPayment(outcome, now);
        String action = "CREDIT_CARD_AUTOMATIC_PAYMENT_" + outcome.name();
        var state = AuditState.status(outcome.name());
        if (outcome == AutomaticPaymentOutcome.NO_PAYMENT_ACCOUNT || outcome == AutomaticPaymentOutcome.INVALID_PAYMENT_ACCOUNT) {
            audit.recordSystemOutcome(action, "CREDIT_CARD_BILLING_CYCLE", cycleId.toString(), null, state, null,
                    AuditCommunication.customer(NotificationType.CARD_PAYMENT_SOURCE_UNAVAILABLE, card.getCustomerId(), cycleId));
        } else {
            audit.recordSystemEvent(action, "CREDIT_CARD_BILLING_CYCLE", cycleId.toString(), null, state, null);
        }
        return outcome == AutomaticPaymentOutcome.MISSED_WINDOW ? AutomaticRun.MISSED_WINDOW : AutomaticRun.COMPLETED;
    }

    private boolean allocatedAtOrAfterCutoff(CreditCardBillingCycle cycle) {
        return records.createQuery("""
                select count(a) from CreditCardCycleAllocation a
                where a.creditCardBillingCycleId = :cycle and a.allocatedAt >= :cutoff
                """, Long.class).setParameter("cycle", cycle.getId()).setParameter("cutoff", cycle.cutoff())
                .getSingleResult() > 0;
    }

    private CreditCardSettlementPosting.Event repay(CreditCard card, UUID cycle, PaymentSource source, Money amount,
                                                      boolean automatic, String remark, String failure,
                                                      List<CreditCardBillingCycle> cycles,
                                                      List<CreditCardBilling.Allocation> allocations) {
        var account = new CreditCardSettlementPosting.Source(source.id(), source.branchId(), source.number(), source.balance());
        return posting.repay(CreditCardBilling.financeCard(card), cycle, account, amount, automatic, remark, failure, event -> {
            if (automatic) {
                requireWithinAutomaticWindow(event.time(), cycles.getFirst());
            }
            accounts.debitCreditCardPayment(source, amount, event.time());
            card.applyRepayment(amount, event.time());
            allocations.addAll(billing.allocate(cycles, amount, event.id(), event.time()));
        });
    }

    private static void requireWithinAutomaticWindow(Instant postedAt, CreditCardBillingCycle cycle) {
        if (!postedAt.isBefore(cycle.cutoff())) {
            throw CreditCards.conflict("AUTOMATIC_PAYMENT_WINDOW_ENDED", "The automatic payment window elapsed.");
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page history(AuthenticatedIdentity actor, UUID card, HistoryFilter filter) {
        cards.read(actor, card);
        if (filter.page() < 0 || filter.size() < 1 || filter.size() > 100
                || filter.from() != null && filter.to() != null && filter.from().isAfter(filter.to())) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid payment history filters.");
        }
        var params = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource("card", card);
        var where = new StringBuilder(" FROM financial_transaction WHERE transaction_type = 'CREDIT_CARD_PAYMENT' AND credit_card_id = :card");
        if (filter.from() != null) {
            where.append(" AND transaction_at >= :fromDate");
            params.addValue("fromDate", filter.from().atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toOffsetDateTime());
        }
        if (filter.to() != null) {
            where.append(" AND transaction_at < :toDate");
            params.addValue("toDate", filter.to().plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toOffsetDateTime());
        }
        if (filter.status() != null) {
            where.append(" AND status = :status");
            params.addValue("status", filter.status().name());
        }
        if (filter.method() != null) {
            where.append(" AND payment_method = :method");
            params.addValue("method", filter.method().name());
        }
        if (filter.sourceAccountId() != null) {
            where.append(" AND credit_card_payment_source_id = :source");
            params.addValue("source", filter.sourceAccountId());
        }
        long count = jdbc.sql("SELECT count(*)" + where).paramSource(params).query(Long.class).single();
        params.addValue("size", filter.size()).addValue("offset", (long) filter.page() * filter.size());
        var history = jdbc.sql("""
                SELECT transaction_reference, credit_card_payment_source_id, amount, status, payment_method, transaction_at, failure_reason
                """ + where + " ORDER BY transaction_at DESC, id DESC LIMIT :size OFFSET :offset")
                .paramSource(params).query((row, index) -> new History(row.getString("transaction_reference"),
                        row.getObject("credit_card_payment_source_id", UUID.class), row.getBigDecimal("amount"),
                        row.getString("status"), row.getString("payment_method"),
                        row.getObject("transaction_at", java.time.OffsetDateTime.class).toInstant(), row.getString("failure_reason"))).list();
        return new Page(history, filter.page(), filter.size(), count);
    }

    public sealed interface PaymentResult permits Pending, Completed {}
    public record Pending(Challenge verification) implements PaymentResult {}
    public record Completed(Receipt receipt) implements PaymentResult {}

    private record SourceLink(UUID owner, UUID account, LocalDate dueDate) {}

    public enum AutomaticRun { COMPLETED, DEFERRED, MISSED_WINDOW }

    public enum PaymentStatus { SUCCESS, FAILED }
    public enum PaymentMethod { CREDIT_CARD_MANUAL_PAYMENT, CREDIT_CARD_AUTOMATIC_PAYMENT }

    public record HistoryFilter(LocalDate from, LocalDate to, int page, int size, PaymentStatus status,
                                PaymentMethod method, UUID sourceAccountId) {}

    public record Receipt(String transactionReference, UUID sourceAccountId, BigDecimal amount, BigDecimal outstandingAmount,
                          String status, Instant transactionAt, List<CreditCardBilling.Allocation> allocations) {}
    public record History(String transactionReference, UUID sourceAccountId, BigDecimal amount, String status,
                          String paymentMethod, Instant transactionAt, String failureCode) {}
    public record Page(List<History> items, int page, int pageSize, long totalElements) {
        @JsonProperty
        public long totalPages() {
            return Math.ceilDiv(totalElements, pageSize);
        }
    }
}

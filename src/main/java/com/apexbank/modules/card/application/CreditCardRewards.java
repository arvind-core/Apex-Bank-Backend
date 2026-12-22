package com.apexbank.modules.card.application;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.domain.CreditCardReward;
import com.apexbank.modules.card.domain.CreditCardReward.Consumption;
import com.apexbank.modules.card.domain.CreditCardReward.Kind;
import com.apexbank.modules.card.domain.CreditCardReward.Lot;
import com.apexbank.modules.configuration.domain.CreditCardPolicy.Rewards;
import com.apexbank.modules.finance.application.central.CreditCardPurchasePosting;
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
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class CreditCardRewards {
    private static final Duration RETENTION = Duration.ofDays(1);
    private final CreditCards cards;
    private final CreditCardBilling billing;
    private final CreditCardSettlementPosting posting;
    private final EntityManager records;
    private final JdbcClient jdbc;
    private final AuditRecorder audit;
    private final IdempotencyService idempotency;
    private final JsonMapper json;

    static Earning earning(Money base, String category, Rewards policy) {
        if (policy == null || !policy.pointsPerRupee().containsKey(category)) {
            return Earning.NONE;
        }
        var rate = policy.pointsPerRupee().get(category);
        try {
            long points = Rewards.pointsFor(base.value(), rate);
            if (points == 0) {
                return Earning.NONE;
            }
            return new Earning(points, policy.valueOf(points), policy.inrPerPoint(), rate, policy.expiryDays());
        } catch (ArithmeticException | IllegalArgumentException overflow) {
            // Existing cards or stored credit can allow a charge above the current policy's limit.
            throw new ApexBankException("CREDIT_CARD_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "The reward configuration cannot represent earnings for this purchase.");
        }
    }

    void recordEarn(UUID card, CreditCardPurchasePosting.Posted purchase, Earning earning) {
        if (earning.points() == 0) {
            return;
        }
        var reward = CreditCardReward.earn(card, purchase.rewardTransactionId(), purchase.transactionId(), earning.points(),
                earning.inrPerPoint(), earning.rate(), purchase.postedAt().plus(Duration.ofDays(earning.expiryDays())), purchase.postedAt());
        records.persist(reward);
        records.flush();
        records.persist(new Lot(reward));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Balance get(AuthenticatedIdentity actor, UUID cardId) {
        cards.read(actor, cardId);
        return balance(cardId, cards.now());
    }

    Balance balance(UUID cardId, Instant now) {
        return jdbc.sql("""
                SELECT coalesce(sum(l.remaining_points), 0) AS points,
                       coalesce(sum(l.remaining_points * r.earned_inr_per_point), 0) AS value
                FROM credit_card_reward_lot l JOIN credit_card_reward r ON r.id = l.id
                WHERE l.credit_card_id = :card AND l.remaining_points > 0 AND l.expires_at > :now
                """).param("card", cardId).param("now", now.atOffset(ZoneOffset.UTC))
                .query((row, index) -> new Balance(row.getBigDecimal("points"), row.getBigDecimal("value"))).single();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page history(AuthenticatedIdentity actor, UUID cardId, LocalDate from, LocalDate to, int page, int size) {
        cards.read(actor, cardId);
        if (page < 0 || size < 1 || size > 100 || page > Integer.MAX_VALUE / size || from != null && to != null && from.isAfter(to)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid reward history filters.");
        }
        String scope = " from CreditCardReward r where r.creditCardId = :card"
                + (from == null ? "" : " and r.createdAt >= :from") + (to == null ? "" : " and r.createdAt < :to");
        var count = records.createQuery("select count(r)" + scope, Long.class).setParameter("card", cardId);
        var read = records.createQuery(scope + " order by r.createdAt desc, r.id desc", CreditCardReward.class)
                .setParameter("card", cardId).setFirstResult(page * size).setMaxResults(size);
        if (from != null) {
            var start = from.atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
            count.setParameter("from", start);
            read.setParameter("from", start);
        }
        if (to != null) {
            var end = to.plusDays(1).atStartOfDay(CreditCardBillingCycle.BUSINESS_ZONE).toInstant();
            count.setParameter("to", end);
            read.setParameter("to", end);
        }
        var history = read.getResultList().stream().map(reward -> new History(reward.getId(), reward.getEventType(), reward.getPoints(),
                reward.getValue(), reward.getEarnedInrPerPoint(), reward.getEarnedPointsPerRupee(), reward.getPurchaseTransactionId(),
                reward.getExpiresAt(), reward.getCreatedAt())).toList();
        return new Page(history, page, size, count.getSingleResult());
    }

    @Transactional
    public Receipt redeem(AuthenticatedIdentity actor, UUID cardId, long requested, String key) {
        if (requested <= 0) {
            throw redemptionNotAllowed();
        }
        var card = cards.lock(actor, cardId);
        var fingerprint = RequestFingerprint.builder("CreditCardRewardRedemption").uuid("card", cardId)
                .longValue("points", requested).build();
        var snapshot = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), "CREDIT_CARD_REWARD_REDEMPTION"),
                key, fingerprint, RETENTION, () -> redeemNew(actor, card, requested));
        return json.readValue(snapshot.payload(), Receipt.class);
    }

    private Snapshot redeemNew(AuthenticatedIdentity actor, CreditCard card, long requested) {
        if (card.getStatus() == CreditCard.Status.CLOSED || balance(card.getId(), cards.now()).availablePoints().compareTo(BigDecimal.valueOf(requested)) < 0) {
            throw redemptionNotAllowed();
        }
        var now = cards.now();
        var lots = records.createQuery("""
                from CreditCardRewardLot l where l.creditCardId = :card and l.remainingPoints > 0 and l.expiresAt > :now
                order by l.expiresAt, l.id
                """, Lot.class).setParameter("card", card.getId()).setParameter("now", now).getResultList();
        var portions = new ArrayList<Portion>();
        Money value = Money.ZERO;
        long left = requested;
        for (var lot : lots) {
            if (left == 0) {
                break;
            }
            long points = Math.min(lot.getRemainingPoints(), left);
            portions.add(new Portion(lot, points));
            value = value.add(monetaryValue(lot, points));
            left -= points;
        }
        if (left != 0) {
            throw redemptionNotAllowed();
        }
        Money total = value;
        Money debt = new Money(card.getOutstandingAmount().min(total.value()));
        billing.ensureCurrentOpen(card, now);
        var cycles = billing.lockCollectible(card.getId(), true);
        var event = posting.redeem(CreditCardBilling.financeCard(card), total, debt, posted -> {
            if (portions.stream().anyMatch(portion -> !posted.time().isBefore(portion.lot().getExpiresAt()))) {
                throw redemptionNotAllowed();
            }
            card.applyReward(total, debt, posted.time());
            billing.allocate(cycles, debt, posted.id(), posted.time());
            var reward = CreditCardReward.event(card.getId(), posted.id(), Kind.REDEEM, requested, total, posted.time());
            consume(reward, portions);
        });
        audit.recordActorEvent(actor.userId(), actor.role(), null, "CREDIT_CARD_REWARDS_REDEEMED",
                "FINANCIAL_TRANSACTION", event.id().toString());
        return new Snapshot(event.id(), json.writeValueAsString(new Receipt(event.reference(), requested, total.value(), debt.value(),
                card.getCreditBalance(), event.time())));
    }

    @Transactional
    public void expire(UUID cardId, UUID lotId) {
        var card = records.find(CreditCard.class, cardId, LockModeType.PESSIMISTIC_WRITE);
        var lot = records.find(Lot.class, lotId);
        if (card == null || lot == null || !cardId.equals(lot.getCreditCardId()) || lot.getRemainingPoints() == 0
                || cards.now().isBefore(lot.getExpiresAt())) {
            return;
        }
        expirePortions(card, List.of(new Portion(lot, lot.getRemainingPoints())));
    }

    @Transactional
    public void expireBeforeClosure(AuthenticatedIdentity actor, UUID cardId) {
        var card = cards.lock(actor, cardId);
        if (card.getStatus() == CreditCard.Status.CLOSED) {
            return;
        }
        var lots = records.createQuery("""
                from CreditCardRewardLot l where l.creditCardId = :card and l.remainingPoints > 0 and l.expiresAt <= :now
                order by l.expiresAt, l.id
                """, Lot.class).setParameter("card", cardId).setParameter("now", cards.now()).setMaxResults(100).getResultList();
        var portions = new ArrayList<Portion>();
        long capacity = Long.MAX_VALUE;
        for (var lot : lots) {
            long expired = Math.min(lot.getRemainingPoints(), capacity);
            portions.add(new Portion(lot, expired));
            capacity -= expired;
            if (capacity == 0) {
                break;
            }
        }
        if (!portions.isEmpty()) {
            expirePortions(card, portions);
        }
    }

    private void expirePortions(CreditCard card, List<Portion> portions) {
        long points = portions.stream().mapToLong(Portion::points).sum();
        Money value = portions.stream().map(portion -> monetaryValue(portion.lot(), portion.points())).reduce(Money.ZERO, Money::add);
        var event = posting.expire(CreditCardBilling.financeCard(card), value, posted ->
                consume(CreditCardReward.event(card.getId(), posted.id(), Kind.EXPIRE, points, value, posted.time()), portions));
        audit.recordSystemEvent("CREDIT_CARD_REWARDS_EXPIRED", "FINANCIAL_TRANSACTION", event.id().toString(),
                null, null, null);
    }

    private Money monetaryValue(Lot lot, long points) {
        return new Money(records.find(CreditCardReward.class, lot.getId()).getEarnedInrPerPoint().multiply(BigDecimal.valueOf(points)));
    }

    private void consume(CreditCardReward event, List<Portion> portions) {
        records.persist(event);
        records.flush();
        for (var portion : portions) {
            portion.lot().take(portion.points());
            records.persist(new Consumption(event, portion.lot(), portion.points()));
        }
    }

    private static ApexBankException redemptionNotAllowed() {
        return new ApexBankException("REWARD_REDEMPTION_NOT_ALLOWED", HttpStatus.UNPROCESSABLE_CONTENT,
                "The credit card has insufficient eligible reward points.");
    }

    private record Portion(Lot lot, long points) {}
    record Earning(long points, Money value, BigDecimal inrPerPoint, BigDecimal rate, int expiryDays) {
        private static final Earning NONE = new Earning(0, Money.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0);
    }

    public record Balance(BigDecimal availablePoints, BigDecimal availableValue) {}
    public record History(UUID rewardId, Kind eventType, long points, BigDecimal value, BigDecimal inrPerPoint,
                          BigDecimal earningRate, UUID purchaseTransactionId, Instant expiresAt, Instant createdAt) {}
    public record Page(List<History> items, int page, int pageSize, long totalElements) {
        @JsonProperty
        public long totalPages() {
            return Math.ceilDiv(totalElements, pageSize);
        }
    }
    public record Receipt(String transactionReference, long points, BigDecimal value, BigDecimal debtReduction,
                          BigDecimal creditBalance, Instant redeemedAt) {}
}

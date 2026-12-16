package com.apexbank.modules.card.domain;

import com.apexbank.shared.money.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

@Entity
@Immutable
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "credit_card_reward")
public class CreditCardReward {
    public enum Kind { EARN, REDEEM, EXPIRE }

    @Id
    private UUID id;
    private UUID creditCardId;
    private UUID financialTransactionId;
    private UUID purchaseTransactionId;
    @Enumerated(EnumType.STRING)
    private Kind eventType;
    private long points;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal value;
    @Column(columnDefinition = "credit_card_money")
    private BigDecimal earnedInrPerPoint;
    private BigDecimal earnedPointsPerRupee;
    private Instant expiresAt;
    private Instant createdAt;

    public static CreditCardReward earn(UUID card, UUID event, UUID purchase, long points, BigDecimal unitValue,
                                        BigDecimal earnRate, Instant expiresAt, Instant now) {
        var reward = event(card, event, Kind.EARN, points,
                Money.positive(unitValue.multiply(BigDecimal.valueOf(points))), now);
        reward.purchaseTransactionId = purchase;
        reward.earnedInrPerPoint = unitValue;
        reward.earnedPointsPerRupee = earnRate;
        reward.expiresAt = expiresAt;
        return reward;
    }

    public static CreditCardReward event(UUID card, UUID reference, Kind kind, long points, Money amount, Instant now) {
        if (points <= 0) {
            throw new IllegalArgumentException("Reward events require whole positive points");
        }
        var reward = new CreditCardReward();
        reward.id = UUID.randomUUID();
        reward.creditCardId = card;
        reward.financialTransactionId = reference;
        reward.eventType = kind;
        reward.points = points;
        reward.value = Money.positive(amount.value()).value();
        reward.createdAt = now;
        return reward;
    }

    @Entity(name = "CreditCardRewardLot")
    @Table(name = "credit_card_reward_lot")
    @Getter
    @NoArgsConstructor(access = AccessLevel.PROTECTED)
    public static class Lot {
        @Id
        private UUID id;
        private UUID creditCardId;
        private Instant expiresAt;
        private long remainingPoints;

        public Lot(CreditCardReward earning) {
            if (earning.eventType != Kind.EARN) {
                throw new IllegalArgumentException("Only an earning event can create a reward lot");
            }
            id = earning.id;
            creditCardId = earning.creditCardId;
            expiresAt = earning.expiresAt;
            remainingPoints = earning.points;
        }

        public void take(long points) {
            if (points <= 0 || remainingPoints < points) {
                throw new IllegalArgumentException("Insufficient remaining points in the lot");
            }
            remainingPoints -= points;
        }
    }

    @Entity(name = "CreditCardRewardConsumption")
    @Table(name = "credit_card_reward_consumption")
    @Immutable
    @NoArgsConstructor(access = AccessLevel.PROTECTED)
    public static class Consumption {
        @Id
        private UUID id;
        private UUID rewardEventId;
        private UUID rewardLotId;
        private UUID creditCardId;
        private long points;

        public Consumption(CreditCardReward event, Lot lot, long points) {
            id = UUID.randomUUID();
            rewardEventId = event.id;
            rewardLotId = lot.id;
            creditCardId = event.creditCardId;
            this.points = points;
        }
    }
}

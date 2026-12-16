package com.apexbank.modules.trustscore.domain.score;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Table(name = "trust_score")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TrustScore {

    public static final int MIN_SCORE = 1;
    public static final int MAX_SCORE = 100;

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(
            name = "customer_id",
            nullable = false,
            unique = true,
            updatable = false
    )
    private UUID customerId;

    @Column(name = "current_score", nullable = false)
    private int currentScore;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    private TrustScore(
            UUID customerId,
            int initialScore,
            Instant now
    ) {
        this.customerId = Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        this.currentScore = validateScore(initialScore);

        Instant timestamp = Objects.requireNonNull(
                now,
                "now must not be null"
        );

        this.createdAt = timestamp;
        this.updatedAt = timestamp;
    }

    public static TrustScore initialize(
            UUID customerId,
            int initialScore,
            Instant now
    ) {
        return new TrustScore(
                customerId,
                initialScore,
                now
        );
    }

    void applyWeight(int weight, Instant recordedAt) {
        currentScore = Math.clamp(currentScore + weight, MIN_SCORE, MAX_SCORE);
        if (recordedAt.isAfter(updatedAt)) {
            updatedAt = recordedAt;
        }
    }

    static int validateScore(int score) {
        if (score < MIN_SCORE || score > MAX_SCORE) {
            throw new IllegalArgumentException(
                    "Trust Score must be between 1 and 100"
            );
        }

        return score;
    }
}
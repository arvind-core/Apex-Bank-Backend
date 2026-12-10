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
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.UuidGenerator;

@Entity
@Immutable
@Table(name = "trust_score_history")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class TrustScoreHistory {

    public static final String INITIALIZATION_REASON =
            "CUSTOMER_REGISTRATION";

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(
            name = "trust_score_id",
            nullable = false,
            updatable = false
    )
    private UUID trustScoreId;

    @Column(name = "previous_score", updatable = false)
    private Integer previousScore;

    @Column(
            name = "new_score",
            nullable = false,
            updatable = false
    )
    private int newScore;

    @Column(
            name = "reason",
            nullable = false,
            length = 100,
            updatable = false
    )
    private String reason;

    @Column(
            name = "created_at",
            nullable = false,
            updatable = false
    )
    private Instant createdAt;

    private TrustScoreHistory(TrustScore trustScore) {

        Objects.requireNonNull(
                trustScore,
                "trustScore must not be null"
        );

        this.trustScoreId = Objects.requireNonNull(
                trustScore.getId(),
                "Trust Score must be persisted before creating history"
        );

        this.previousScore = null;

        this.newScore = TrustScore.validateScore(
                trustScore.getCurrentScore()
        );

        this.reason = INITIALIZATION_REASON;

        this.createdAt = Objects.requireNonNull(
                trustScore.getCreatedAt(),
                "Trust Score creation timestamp must not be null"
        );
    }

    public static TrustScoreHistory initialEntry(
            TrustScore trustScore
    ) {
        return new TrustScoreHistory(trustScore);
    }
}
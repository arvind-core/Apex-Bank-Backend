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

    public static final String BILLING_CYCLE = "CREDIT_CARD_BILLING_CYCLE";
    public static final String STATEMENT_REPAYMENT = "STATEMENT_REPAYMENT";

    @Column(length = 32, updatable = false)
    private String sourceType;

    @Column(updatable = false)
    private UUID sourceId;

    @Column(length = 32, updatable = false)
    private String outcomeFamily;

    @Column(updatable = false)
    private Instant effectiveAt;

    @Column(updatable = false)
    private Integer weight;

    @Column(updatable = false)
    private Long policyVersion;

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


    public static TrustScoreHistory recordStatement(TrustScore score, UUID cycleId, StatementOutcome outcome,
                                                    Instant cutoff, Instant recordedAt, int weight, long policyVersion) {
        if (weight < -100 || weight > 100 || (outcome == StatementOutcome.STATEMENT_MINIMUM_MISSED && weight > 0)
                || (outcome != StatementOutcome.STATEMENT_MINIMUM_MISSED && weight < 0)
                || policyVersion < 1 || cutoff.isAfter(recordedAt)) {
            throw new IllegalArgumentException("Invalid Trust Score statement decision");
        }
        var entry = new TrustScoreHistory();
        entry.trustScoreId = Objects.requireNonNull(score.getId());
        entry.sourceType = BILLING_CYCLE;
        entry.sourceId = Objects.requireNonNull(cycleId);
        entry.outcomeFamily = STATEMENT_REPAYMENT;
        entry.reason = outcome.name();
        entry.effectiveAt = cutoff;
        entry.createdAt = recordedAt;
        entry.weight = weight;
        entry.policyVersion = policyVersion;
        entry.previousScore = score.getCurrentScore();
        score.applyWeight(weight, recordedAt);
        entry.newScore = score.getCurrentScore();
        return entry;
    }
}

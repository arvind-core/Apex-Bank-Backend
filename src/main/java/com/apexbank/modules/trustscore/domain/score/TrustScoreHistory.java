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

    public enum LoanOutcome {
        INSTALLMENT_PAID_ON_TIME("LOAN_INSTALLMENT", "INSTALLMENT_REPAYMENT"),
        INSTALLMENT_MISSED("LOAN_INSTALLMENT", "INSTALLMENT_REPAYMENT"),
        LOAN_PAID_OFF_CLEANLY("LOAN", "LOAN_PAYOFF");

        private final String sourceType;
        private final String family;

        LoanOutcome(String sourceType, String family) {
            this.sourceType = sourceType;
            this.family = family;
        }

        public String sourceType() { return sourceType; }
        public String family() { return family; }
    }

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
        return recordDecision(score, BILLING_CYCLE, cycleId, STATEMENT_REPAYMENT, outcome.name(),
                outcome == StatementOutcome.STATEMENT_MINIMUM_MISSED, cutoff, recordedAt, weight, policyVersion);
    }

    public static TrustScoreHistory recordLoan(TrustScore score, UUID sourceId, LoanOutcome outcome,
                                                Instant effective, Instant recordedAt, int weight, long policyVersion) {
        return recordDecision(score, outcome.sourceType(), sourceId, outcome.family(), outcome.name(),
                outcome == LoanOutcome.INSTALLMENT_MISSED, effective, recordedAt, weight, policyVersion);
    }

    private static TrustScoreHistory recordDecision(TrustScore score, String sourceType, UUID sourceId, String family, String reason,
            boolean missed, Instant cutoff, Instant recordedAt, int weight, long policyVersion) {
        if (weight < -100 || weight > 100 || (missed && weight > 0) || (!missed && weight < 0)
                || policyVersion < 1 || cutoff.isAfter(recordedAt)) {
            throw new IllegalArgumentException("Invalid Trust Score repayment decision");
        }
        var entry = new TrustScoreHistory();
        entry.trustScoreId = Objects.requireNonNull(score.getId());
        entry.sourceType = sourceType;
        entry.sourceId = Objects.requireNonNull(sourceId);
        entry.outcomeFamily = family;
        entry.reason = reason;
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

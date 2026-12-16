package com.apexbank.modules.trustscore.application.scoring;

import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.trustscore.domain.score.StatementOutcome;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreHistoryRepository;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class RecordStatementTrustScore {
    private final DebitCardConfiguration configuration;
    private final TrustScoreRepository scores;
    private final TrustScoreHistoryRepository history;
    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Decision> record(UUID customerId, UUID cycleId, StatementOutcome outcome, Instant cutoff) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Trust Score decisions require a writable transaction.");
        }
        Objects.requireNonNull(customerId);
        Objects.requireNonNull(cycleId);
        Objects.requireNonNull(outcome);
        if (cutoff.isAfter(clock.instant()) || !cutoff.equals(cutoff.truncatedTo(ChronoUnit.MICROS))) {
            throw new IllegalArgumentException("Invalid statement cutoff");
        }
        var effective = configuration.trustScoreAt(cutoff);
        if (effective.isEmpty()) {
            return Optional.empty();
        }
        var score = scores.lockByCustomerId(customerId).orElseThrow(() ->
                new ApexBankException("TRUST_SCORE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                        "The customer's Trust Score is temporarily unavailable."));
        var prior = history.findBySourceTypeAndSourceIdAndOutcomeFamily(
                TrustScoreHistory.BILLING_CYCLE, cycleId, TrustScoreHistory.STATEMENT_REPAYMENT);
        if (prior.isPresent()) {
            var entry = prior.get();
            if (!score.getId().equals(entry.getTrustScoreId()) || !outcome.name().equals(entry.getReason())
                    || !cutoff.equals(entry.getEffectiveAt())) {
                throw new ApexBankException("TRUST_SCORE_EVIDENCE_CONFLICT", HttpStatus.CONFLICT,
                        "A different Trust Score outcome was recorded for this statement.");
            }
            return Optional.of(Decision.from(entry));
        }
        var policy = effective.get();
        int weight = switch (outcome) {
            case STATEMENT_PAID_IN_FULL -> policy.policy().statementPaidInFull();
            case STATEMENT_MINIMUM_MET -> policy.policy().statementMinimumMet();
            case STATEMENT_MINIMUM_MISSED -> policy.policy().statementMinimumMissed();
        };
        var entry = TrustScoreHistory.recordStatement(score, cycleId, outcome, cutoff,
                clock.instant().truncatedTo(ChronoUnit.MICROS), weight, policy.version());
        return Optional.of(Decision.from(history.saveAndFlush(entry)));
    }

    public record Decision(UUID id, int previousScore, int newScore, int weight, long policyVersion) {
        private static Decision from(TrustScoreHistory entry) {
            return new Decision(entry.getId(), entry.getPreviousScore(), entry.getNewScore(),
                    entry.getWeight(), entry.getPolicyVersion());
        }
    }
}

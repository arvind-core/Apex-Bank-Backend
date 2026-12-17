package com.apexbank.modules.trustscore.application.scoring;

import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.TrustScorePolicy;
import com.apexbank.modules.trustscore.domain.score.StatementOutcome;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory;
import com.apexbank.modules.trustscore.domain.score.TrustScore;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory.LoanOutcome;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreHistoryRepository;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreRepository;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.ToIntFunction;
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
        return record(customerId, cycleId, TrustScoreHistory.BILLING_CYCLE, TrustScoreHistory.STATEMENT_REPAYMENT,
                outcome.name(), cutoff, policy -> switch (outcome) {
                    case STATEMENT_PAID_IN_FULL -> policy.statementPaidInFull();
                    case STATEMENT_MINIMUM_MET -> policy.statementMinimumMet();
                    case STATEMENT_MINIMUM_MISSED -> policy.statementMinimumMissed();
                }, (score, now, weight, version) -> TrustScoreHistory.recordStatement(score, cycleId, outcome, cutoff, now, weight, version));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Decision> recordLoan(UUID customerId, UUID sourceId, LoanOutcome outcome, Instant effective) {
        return record(customerId, sourceId, outcome.sourceType(), outcome.family(), outcome.name(), effective,
                policy -> switch (outcome) {
                    case INSTALLMENT_PAID_ON_TIME -> policy.installmentPaidOnTime();
                    case INSTALLMENT_MISSED -> policy.installmentMissed();
                    case LOAN_PAID_OFF_CLEANLY -> policy.loanPaidOffCleanly();
                }, (score, now, weight, version) -> TrustScoreHistory.recordLoan(score, sourceId, outcome, effective, now, weight, version));
    }

    private Optional<Decision> record(UUID customerId, UUID sourceId, String sourceType, String family, String reason,
                                      Instant cutoff, ToIntFunction<TrustScorePolicy> weightFor, Entry entryFactory) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalTransactionStateException("Trust Score decisions require a writable transaction.");
        }
        Objects.requireNonNull(customerId);
        Objects.requireNonNull(sourceId);
        if (cutoff.isAfter(clock.instant()) || !cutoff.equals(cutoff.truncatedTo(ChronoUnit.MICROS))) {
            throw new IllegalArgumentException("Invalid score effective time");
        }
        var effective = configuration.trustScoreAt(cutoff);
        if (effective.isEmpty()) {
            return Optional.empty();
        }
        var score = scores.lockByCustomerId(customerId).orElseThrow(() ->
                new ApexBankException("TRUST_SCORE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                        "The customer's Trust Score is temporarily unavailable."));
        var prior = history.findBySourceTypeAndSourceIdAndOutcomeFamily(sourceType, sourceId, family);
        if (prior.isPresent()) {
            var entry = prior.get();
            if (!score.getId().equals(entry.getTrustScoreId()) || !reason.equals(entry.getReason())
                    || !cutoff.equals(entry.getEffectiveAt())) {
                throw new ApexBankException("TRUST_SCORE_EVIDENCE_CONFLICT", HttpStatus.CONFLICT,
                        "A different Trust Score outcome was recorded for this obligation.");
            }
            return Optional.of(Decision.from(entry));
        }
        var policy = effective.get();
        var entry = entryFactory.create(score, clock.instant().truncatedTo(ChronoUnit.MICROS),
                weightFor.applyAsInt(policy.policy()), policy.version());
        return Optional.of(Decision.from(history.saveAndFlush(entry)));
    }

    @FunctionalInterface
    private interface Entry {
        TrustScoreHistory create(TrustScore score, Instant time, int weight, long version);
    }

    public record Decision(UUID id, int previousScore, int newScore, int weight, long policyVersion) {
        private static Decision from(TrustScoreHistory entry) {
            return new Decision(entry.getId(), entry.getPreviousScore(), entry.getNewScore(),
                    entry.getWeight(), entry.getPolicyVersion());
        }
    }
}

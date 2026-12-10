package com.apexbank.modules.trustscore.application.initialization;

import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.trustscore.domain.score.TrustScore;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreRepository;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreHistoryRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
public class TrustScoreInitializationService {

    private final BankConfigurationService configurationService;

    private final CustomerIdentityService customerIdentityService;

    private final TrustScoreRepository trustScoreRepository;

    private final TrustScoreHistoryRepository historyRepository;

    private final Clock clock;

    @Transactional(propagation = Propagation.MANDATORY)
    public UUID initialize(UUID customerId) {

        if (TransactionSynchronizationManager
                .isCurrentTransactionReadOnly()) {

            throw new IllegalTransactionStateException(
                    "Trust Score initialization requires "
                            + "a writable transaction"
            );
        }

        Objects.requireNonNull(
                customerId,
                "customerId must not be null"
        );

        if (!customerIdentityService.existsByCustomerId(customerId)) {
            throw new IllegalArgumentException(
                    "Customer does not exist"
            );
        }

        if (trustScoreRepository.existsByCustomerId(customerId)) {
            throw new IllegalStateException(
                    "Trust Score is already initialized for customer"
            );
        }

        int initialScore = configurationService.getInitialTrustScore();

        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        TrustScore trustScore = TrustScore.initialize(
                customerId,
                initialScore,
                now
        );

        TrustScore savedTrustScore =
                trustScoreRepository.saveAndFlush(trustScore);

        TrustScoreHistory history =
                TrustScoreHistory.initialEntry(savedTrustScore);

        historyRepository.saveAndFlush(history);

        return savedTrustScore.getId();
    }
}
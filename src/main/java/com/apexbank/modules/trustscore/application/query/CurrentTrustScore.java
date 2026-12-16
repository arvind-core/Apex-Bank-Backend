package com.apexbank.modules.trustscore.application.query;

import com.apexbank.modules.trustscore.domain.score.TrustScore;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreRepository;
import java.util.OptionalInt;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class CurrentTrustScore {
    private final TrustScoreRepository scores;

    @Transactional(propagation = Propagation.MANDATORY)
    public OptionalInt lock(UUID customerId) {
        return scores.lockByCustomerId(customerId).map(TrustScore::getCurrentScore)
                .map(OptionalInt::of).orElseGet(OptionalInt::empty);
    }
}

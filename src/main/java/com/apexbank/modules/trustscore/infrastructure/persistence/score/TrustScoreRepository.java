package com.apexbank.modules.trustscore.infrastructure.persistence.score;

import com.apexbank.modules.trustscore.domain.score.TrustScore;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface TrustScoreRepository extends Repository<TrustScore, UUID> {

    TrustScore saveAndFlush(TrustScore trustScore);

    @Transactional(readOnly = true)
    boolean existsByCustomerId(UUID customerId);

    @Transactional(readOnly = true)
    Optional<TrustScore> findByCustomerId(UUID customerId);
}
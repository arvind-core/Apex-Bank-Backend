package com.apexbank.modules.trustscore.infrastructure.persistence.score;

import com.apexbank.modules.trustscore.domain.score.TrustScore;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface TrustScoreRepository extends Repository<TrustScore, UUID> {

    TrustScore saveAndFlush(TrustScore trustScore);

    @Transactional(readOnly = true)
    boolean existsByCustomerId(UUID customerId);

    @Transactional(readOnly = true)
    Optional<TrustScore> findByCustomerId(UUID customerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from TrustScore s where s.customerId = :customerId")
    Optional<TrustScore> lockByCustomerId(UUID customerId);
}

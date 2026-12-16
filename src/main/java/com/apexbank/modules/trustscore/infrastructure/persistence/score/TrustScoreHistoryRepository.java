package com.apexbank.modules.trustscore.infrastructure.persistence.score;

import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface TrustScoreHistoryRepository extends Repository<TrustScoreHistory, UUID> {

    TrustScoreHistory saveAndFlush(
            TrustScoreHistory history
    );

    @Transactional(readOnly = true)
    List<TrustScoreHistory>
    findByTrustScoreIdOrderByCreatedAtDescIdDesc(
            UUID trustScoreId
    );

    Optional<TrustScoreHistory> findBySourceTypeAndSourceIdAndOutcomeFamily(String sourceType, UUID sourceId, String outcomeFamily);
}

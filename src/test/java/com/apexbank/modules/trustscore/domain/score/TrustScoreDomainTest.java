package com.apexbank.modules.trustscore.domain.score;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TrustScoreDomainTest {

    private static final Instant NOW =
            Instant.parse("2026-12-06T10:00:00Z");

    @ParameterizedTest
    @ValueSource(ints = {1, 50, 100})
    void initializesValidTrustScore(int initialScore) {

        UUID customerId = UUID.randomUUID();

        TrustScore score = TrustScore.initialize(
                customerId,
                initialScore,
                NOW
        );

        assertThat(score.getId()).isNull();
        assertThat(score.getCustomerId()).isEqualTo(customerId);
        assertThat(score.getCurrentScore()).isEqualTo(initialScore);
        assertThat(score.getCreatedAt()).isEqualTo(NOW);
        assertThat(score.getUpdatedAt()).isEqualTo(NOW);
    }

    @ParameterizedTest
    @ValueSource(ints = {
            Integer.MIN_VALUE,
            -1,
            0,
            101,
            Integer.MAX_VALUE
    })
    void rejectsInvalidInitialScore(int score) {

        assertThatThrownBy(() -> TrustScore.initialize(
                UUID.randomUUID(),
                score,
                NOW
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("between 1 and 100");
    }

    @Test
    void rejectsMissingCustomerId() {

        assertThatThrownBy(() -> TrustScore.initialize(
                null,
                50,
                NOW
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("customerId");
    }

    @Test
    void rejectsMissingTimestamp() {

        assertThatThrownBy(() -> TrustScore.initialize(
                UUID.randomUUID(),
                50,
                null
        ))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("now");
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 50, 100})
    void initialHistoryCapturesExactInitializedState(
            int initialScore
    ) {

        TrustScore score = TrustScore.initialize(
                UUID.randomUUID(),
                initialScore,
                NOW
        );

        UUID scoreId = UUID.randomUUID();

        ReflectionTestUtils.setField(
                score,
                "id",
                scoreId
        );

        TrustScoreHistory history =
                TrustScoreHistory.initialEntry(score);

        assertThat(history.getId()).isNull();

        assertThat(history.getTrustScoreId())
                .isEqualTo(scoreId);

        assertThat(history.getPreviousScore()).isNull();

        assertThat(history.getNewScore())
                .isEqualTo(initialScore);

        assertThat(history.getReason())
                .isEqualTo("CUSTOMER_REGISTRATION");

        assertThat(history.getCreatedAt())
                .isEqualTo(NOW);
    }

    @Test
    void historyRejectsMissingTrustScore() {

        assertThatThrownBy(() ->
                TrustScoreHistory.initialEntry(null)
        )
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("trustScore");
    }

    @Test
    void historyRejectsTrustScoreWithoutIdentifier() {

        TrustScore score = TrustScore.initialize(
                UUID.randomUUID(),
                50,
                NOW
        );

        assertThatThrownBy(() ->
                TrustScoreHistory.initialEntry(score)
        )
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("must be persisted");
    }
}
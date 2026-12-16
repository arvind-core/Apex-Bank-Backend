package com.apexbank.modules.trustscore.infrastructure.persistence.score;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.trustscore.domain.score.TrustScore;
import com.apexbank.modules.trustscore.domain.score.TrustScoreHistory;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreHistoryRepository;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreRepository;
import jakarta.persistence.EntityManager;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.trustscore.support.TrustScoreTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class TrustScorePersistenceIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private TrustScoreRepository scoreRepository;

    @Autowired
    private TrustScoreHistoryRepository historyRepository;

    @Test
    void flywayV8MigrationIsAppliedSuccessfully() {

        assertThat(jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM flyway_schema_history
                    WHERE version = '8'
                      AND script =
                          'V8__create_trust_score_tables.sql'
                      AND success = true
                )
                """)
                .query(Boolean.class)
                .single())
                .isTrue();
    }

    @Test
    void trustScoreSchemaMatchesExpectedDefinition() {

        assertThat(columns("trust_score"))
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "id", "uuid:NO",
                                "customer_id", "uuid:NO",
                                "current_score", "int4:NO",
                                "created_at", "timestamptz:NO",
                                "updated_at", "timestamptz:NO"
                        )
                );
    }

    @Test
    void historySchemaMatchesExpectedDefinition() {

        assertThat(columns("trust_score_history"))
                .containsExactlyInAnyOrderEntriesOf(
                        Map.ofEntries(
                                Map.entry("id", "uuid:NO"),
                                Map.entry("trust_score_id", "uuid:NO"),
                                Map.entry("previous_score", "int4:YES"),
                                Map.entry("new_score", "int4:NO"),
                                Map.entry("reason", "varchar:NO"),
                                Map.entry("created_at", "timestamptz:NO"),
                                Map.entry("source_type", "varchar:YES"),
                                Map.entry("source_id", "uuid:YES"),
                                Map.entry("outcome_family", "varchar:YES"),
                                Map.entry("effective_at", "timestamptz:YES"),
                                Map.entry("weight", "int4:YES"),
                                Map.entry("policy_version", "int8:YES")
                        )
                );
    }

    @Test
    void initialConfigurationColumnIsNullableWithoutDefault() {

        assertThat(columns("bank_configuration"))
                .containsEntry(
                        "initial_trust_score",
                        "int4:YES"
                );

        assertThat(jdbc.sql("""
                SELECT column_default IS NULL
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'bank_configuration'
                  AND column_name = 'initial_trust_score'
                """)
                .query(Boolean.class)
                .single())
                .isTrue();
    }

    @Test
    void requiredIndexesExistAndAreValid() {

        assertIndex(
                "uk_trust_score_customer_id",
                true,
                false
        );

        assertIndex(
                "idx_trust_score_history_score_created_at",
                false,
                false
        );

        assertIndex(
                "uk_trust_score_history_initialization",
                true,
                true
        );
    }

    @Test
    void legacyOtpConfigurationRemainsValid() {

        insertLegacyOtpConfiguration(jdbc);

        assertThat(jdbc.sql("""
                SELECT initial_trust_score IS NULL
                FROM bank_configuration
                WHERE id = 1
                """)
                .query(Boolean.class)
                .single())
                .isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void databaseAcceptsConfigurationBoundaries(
            int initialScore
    ) {

        insertConfiguration(jdbc, initialScore);

        assertThat(jdbc.sql("""
                SELECT initial_trust_score
                FROM bank_configuration
                WHERE id = 1
                """)
                .query(Integer.class)
                .single())
                .isEqualTo(initialScore);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void databaseRejectsInvalidInitialConfiguration(
            int initialScore
    ) {

        assertSqlState(
                () -> insertConfiguration(jdbc, initialScore),
                "23514"
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 100})
    void persistsCurrentScoreAndInitialHistory(
            int initialScore
    ) {

        UUID customerId = customer();

        TrustScore score = scoreRepository.saveAndFlush(
                TrustScore.initialize(
                        customerId,
                        initialScore,
                        NOW
                )
        );

        TrustScoreHistory history =
                historyRepository.saveAndFlush(
                        TrustScoreHistory.initialEntry(score)
                );

        UUID scoreId = score.getId();

        UUID historyId = history.getId();

        assertThat(scoreId).isNotNull();

        assertThat(historyId)
                .isNotNull()
                .isNotEqualTo(scoreId);

        entityManager.clear();

        TrustScore reloaded = scoreRepository
                .findByCustomerId(customerId)
                .orElseThrow();

        assertThat(reloaded.getId()).isEqualTo(scoreId);

        assertThat(reloaded.getCustomerId())
                .isEqualTo(customerId);

        assertThat(reloaded.getCurrentScore())
                .isEqualTo(initialScore);

        assertThat(reloaded.getCreatedAt()).isEqualTo(NOW);

        assertThat(reloaded.getUpdatedAt()).isEqualTo(NOW);

        assertThat(historyRepository
                .findByTrustScoreIdOrderByCreatedAtDescIdDesc(
                        scoreId
                ))
                .singleElement()
                .satisfies(entry -> {

                    assertThat(entry.getId())
                            .isEqualTo(historyId);

                    assertThat(entry.getTrustScoreId())
                            .isEqualTo(scoreId);

                    assertThat(entry.getPreviousScore())
                            .isNull();

                    assertThat(entry.getNewScore())
                            .isEqualTo(initialScore);

                    assertThat(entry.getReason())
                            .isEqualTo("CUSTOMER_REGISTRATION");

                    assertThat(entry.getCreatedAt())
                            .isEqualTo(NOW);
                });
    }

    @Test
    void customerCanExistBeforeScoreInitialization() {

        UUID customerId = customer();

        assertThat(scoreRepository
                .existsByCustomerId(customerId))
                .isFalse();
    }

    @Test
    void rejectsScoreForNonexistentCustomer() {

        assertSqlState(
                () -> insertScore(
                        jdbc,
                        UUID.randomUUID(),
                        50
                ),
                "23503"
        );
    }

    @Test
    void rejectsDuplicateCurrentScore() {

        UUID customerId = customer();

        insertScore(jdbc, customerId, 50);

        assertSqlState(
                () -> insertScore(jdbc, customerId, 75),
                "23505"
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {
            Integer.MIN_VALUE,
            -1,
            0,
            101,
            Integer.MAX_VALUE
    })
    void rejectsInvalidCurrentScore(int invalidScore) {

        UUID customerId = customer();

        assertSqlState(
                () -> insertScore(
                        jdbc,
                        customerId,
                        invalidScore
                ),
                "23514"
        );
    }

    @Test
    void rejectsHistoryForNonexistentTrustScore() {

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        UUID.randomUUID(),
                        null,
                        50,
                        "CUSTOMER_REGISTRATION",
                        NOW
                ),
                "23503"
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void rejectsInvalidPreviousScore(int previousScore) {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        scoreId,
                        previousScore,
                        50,
                        "TEST_EVENT",
                        NOW
                ),
                "23514"
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 101})
    void rejectsInvalidNewScore(int newScore) {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        scoreId,
                        null,
                        newScore,
                        "CUSTOMER_REGISTRATION",
                        NOW
                ),
                "23514"
        );
    }

    @Test
    void rejectsNullNewScore() {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        scoreId,
                        null,
                        null,
                        "CUSTOMER_REGISTRATION",
                        NOW
                ),
                "23502"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "   ", "\t"})
    void rejectsBlankHistoryReason(String reason) {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        scoreId,
                        null,
                        50,
                        reason,
                        NOW
                ),
                "23514"
        );
    }

    @Test
    void rejectsNullHistoryReason() {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        scoreId,
                        null,
                        50,
                        null,
                        NOW
                ),
                "23502"
        );
    }

    @Test
    void rejectsDuplicateInitializationHistory() {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        insertHistory(
                jdbc,
                scoreId,
                null,
                50,
                "CUSTOMER_REGISTRATION",
                NOW
        );

        assertSqlState(
                () -> insertHistory(
                        jdbc,
                        scoreId,
                        null,
                        75,
                        "CUSTOMER_REGISTRATION",
                        NOW.plusSeconds(1)
                ),
                "23505"
        );
    }

    @Test
    void supportsMultipleNonInitializationHistoryRecords() {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        UUID initial = insertHistory(
                jdbc,
                scoreId,
                null,
                50,
                "CUSTOMER_REGISTRATION",
                NOW
        );

        UUID second = insertHistory(
                jdbc,
                scoreId,
                50,
                1,
                "TEST_EVENT",
                NOW.plusSeconds(1)
        );

        UUID third = insertHistory(
                jdbc,
                scoreId,
                1,
                100,
                "TEST_EVENT",
                NOW.plusSeconds(2)
        );

        UUID fourth = insertHistory(
                jdbc,
                scoreId,
                100,
                50,
                "TEST_EVENT",
                NOW.plusSeconds(3)
        );

        assertThat(historyRepository
                .findByTrustScoreIdOrderByCreatedAtDescIdDesc(
                        scoreId
                ))
                .extracting(TrustScoreHistory::getId)
                .containsExactly(
                        fourth,
                        third,
                        second,
                        initial
                );
    }

    @Test
    void preventsDeletingCustomerReferencedByTrustScore() {

        UUID customerId = customer();

        insertScore(jdbc, customerId, 50);

        // Remove preferences so their FK does not mask
        // the Trust Score FK being tested.
        jdbc.sql("""
                DELETE FROM customer_preferences
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .update();

        assertSqlState(
                () -> jdbc.sql("""
                        DELETE FROM customer
                        WHERE id = :id
                        """)
                        .param("id", customerId)
                        .update(),
                "23503"
        );
    }

    @Test
    void preventsDeletingScoreReferencedByHistory() {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        insertHistory(
                jdbc,
                scoreId,
                null,
                50,
                "CUSTOMER_REGISTRATION",
                NOW
        );

        assertSqlState(
                () -> jdbc.sql("""
                        DELETE FROM trust_score
                        WHERE id = :id
                        """)
                        .param("id", scoreId)
                        .update(),
                "23503"
        );
    }

    @Test
    void rejectsModificationTimestampBeforeCreation() {

        UUID scoreId = insertScore(jdbc, customer(), 50);

        assertSqlState(
                () -> jdbc.sql("""
                        UPDATE trust_score
                        SET updated_at =
                            created_at - INTERVAL '1 second'
                        WHERE id = :id
                        """)
                        .param("id", scoreId)
                        .update(),
                "23514"
        );
    }

    private UUID customer() {

        return createCustomer(
                jdbc,
                provisioner,
                UUID.randomUUID(),
                "9876543210"
        );
    }

    private Map<String, String> columns(String table) {

        return jdbc.sql("""
                SELECT
                    column_name,
                    udt_name,
                    is_nullable
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = :table
                """)
                .param("table", table)
                .query((rs, rowNumber) -> Map.entry(
                        rs.getString("column_name"),
                        rs.getString("udt_name")
                                + ":"
                                + rs.getString("is_nullable")
                ))
                .list()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue
                ));
    }

    private void assertIndex(
            String indexName,
            boolean unique,
            boolean partial
    ) {

        assertThat(jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_index i
                    JOIN pg_class idx
                        ON idx.oid = i.indexrelid
                    JOIN pg_namespace ns
                        ON ns.oid = idx.relnamespace
                    WHERE ns.nspname = 'public'
                      AND idx.relname = :name
                      AND i.indisvalid
                      AND i.indisready
                      AND i.indisunique = :unique
                      AND (i.indpred IS NOT NULL) = :partial
                )
                """)
                .param("name", indexName)
                .param("unique", unique)
                .param("partial", partial)
                .query(Boolean.class)
                .single())
                .isTrue();
    }
}
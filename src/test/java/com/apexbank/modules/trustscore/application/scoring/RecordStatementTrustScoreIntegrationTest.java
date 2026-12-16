package com.apexbank.modules.trustscore.application.scoring;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.trustscore.domain.score.StatementOutcome;
import com.apexbank.shared.exception.ApexBankException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.trustscore.domain.score.StatementOutcome.*;
import static com.apexbank.modules.trustscore.support.TrustScoreTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import({TestcontainersConfiguration.class, RecordStatementTrustScoreIntegrationTest.ScoringClock.class})
@ActiveProfiles("test")
@SpringBootTest(properties = "spring.datasource.hikari.maximum-pool-size=4")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordStatementTrustScoreIntegrationTest {

    @Autowired private RecordStatementTrustScore scoring;
    @Autowired private JdbcClient jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private CustomerIdentityProvisioner provisioner;

    private Instant cutoff;

    @BeforeAll
    void configure() {
        insertConfiguration(jdbc, 60);
        cutoff = jdbc.sql("SELECT changed_at FROM configuration_history WHERE setting_key = 'trustScorePolicy' AND actor_id IS NULL")
                .query(OffsetDateTime.class).single().toInstant();
    }

    @Test
    void populatedV56UpgradePreservesRegistrationStateAndRecordsRealActivation() {
        String schema = "trust_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var migrations = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        migrations.target("56").load().migrate();
        try {
            var score = tx().execute(status -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                insertConfiguration(jdbc, 64);
                var account = UUID.randomUUID();
                var owner = createCustomer(jdbc, provisioner, account, syntheticMobile(account));
                var id = insertScore(jdbc, owner, 64);
                insertHistory(jdbc, id, null, 64, "CUSTOMER_REGISTRATION", NOW);
                jdbc.sql("UPDATE bank_configuration SET configuration_version = 12 WHERE id = 1").update();
                return id;
            });
            var upgraded = migrations.target("57").load();
            assertThat(upgraded.migrate().migrationsExecuted).isOne();
            upgraded.validate();
            tx().executeWithoutResult(status -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                assertThat(jdbc.sql("SELECT current_score FROM trust_score WHERE id = :id").param("id", score)
                        .query(Integer.class).single()).isEqualTo(64);
                assertThat(jdbc.sql("SELECT reason FROM trust_score_history WHERE trust_score_id = :id AND source_id IS NULL")
                        .param("id", score).query(String.class).list()).containsExactly("CUSTOMER_REGISTRATION");
                assertThat(jdbc.sql("SELECT configuration_version FROM bank_configuration").query(Long.class).single())
                        .isEqualTo(13L);
                assertThat(jdbc.sql("""
                        SELECT version FROM configuration_history WHERE setting_key = 'trustScorePolicy'
                            AND actor_id IS NULL AND previous_value IS NULL AND changed_at > :registration
                        """).param("registration", NOW.atOffset(ZoneOffset.UTC)).query(Long.class).list())
                        .containsExactly(13L);
            });
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    void clampsOnceAndRetainsDecisionsEvenAtTheBoundsAndForZeroWeight() {
        var high = customer(100);
        var full = UUID.randomUUID();
        var first = record(high, full, STATEMENT_PAID_IN_FULL);
        assertThat(first.previousScore()).isEqualTo(100);
        assertThat(first.newScore()).isEqualTo(100);
        record(high, UUID.randomUUID(), STATEMENT_MINIMUM_MISSED);
        assertThat(record(high, full, STATEMENT_PAID_IN_FULL)).isEqualTo(first);
        assertThat(currentScore(jdbc, high)).isEqualTo(95);

        var low = customer(3);
        assertThat(record(low, UUID.randomUUID(), STATEMENT_MINIMUM_MISSED).newScore()).isEqualTo(1);
        var neutral = record(low, UUID.randomUUID(), STATEMENT_MINIMUM_MET);
        assertThat(neutral.weight()).isZero();
        assertThat(neutral.previousScore()).isEqualTo(1);
        assertThat(neutral.newScore()).isEqualTo(1);
    }

    @Test
    void skipsEarlierCutoffsAndFailsVisiblyWhenAnActiveOutcomeHasNoScore() {
        var missing = UUID.randomUUID();
        var cycle = UUID.randomUUID();
        var earlier = tx().execute(status -> scoring.record(missing, cycle, STATEMENT_PAID_IN_FULL, cutoff.minusNanos(1000)));
        assertThat(earlier).isEmpty();
        assertThatThrownBy(() -> record(missing, cycle, STATEMENT_PAID_IN_FULL))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("temporarily unavailable");
        assertThatThrownBy(() -> scoring.record(missing, cycle, STATEMENT_PAID_IN_FULL, cutoff))
                .isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void contradictoryEvidenceCannotReplacePriorDecisionIncludingWithAnotherCustomer() {
        var owner = customer(50);
        var other = customer(60);
        var cycle = UUID.randomUUID();
        var result = record(owner, cycle, STATEMENT_PAID_IN_FULL);
        assertThatThrownBy(() -> record(owner, cycle, STATEMENT_MINIMUM_MISSED))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("different Trust Score outcome");
        assertThatThrownBy(() -> record(other, cycle, STATEMENT_PAID_IN_FULL))
                .isInstanceOf(ApexBankException.class).hasMessageContaining("different Trust Score outcome");
        assertThat(currentScore(jdbc, owner)).isEqualTo(51);
        assertThat(currentScore(jdbc, other)).isEqualTo(60);
        assertSqlState(() -> tx().executeWithoutResult(status ->
                jdbc.sql("UPDATE trust_score_history SET reason = 'OTHER' WHERE id = :id").param("id", result.id()).update()),
                "23514");
        assertSqlState(() -> tx().executeWithoutResult(status ->
                jdbc.sql("DELETE FROM trust_score_history WHERE id = :id").param("id", result.id()).update()),
                "23514");
    }

    @Test
    void rollsBackScoreAndDecisionWhenTheCallerFails() {
        var owner = customer(40);
        var cycle = UUID.randomUUID();
        assertThatThrownBy(() -> tx().executeWithoutResult(status -> {
            scoring.record(owner, cycle, STATEMENT_PAID_IN_FULL, cutoff);
            throw new IllegalStateException("Injected failure after score write");
        })).hasMessage("Injected failure after score write");
        assertThat(currentScore(jdbc, owner)).isEqualTo(40);
        assertThat(record(owner, cycle, STATEMENT_PAID_IN_FULL).newScore()).isEqualTo(41);
    }

    @Test
    void concurrentSourcesSerializeOnTheScoreAndConcurrentRedeliveryReusesTheDecision() throws Exception {
        var owner = customer(99);
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        var firstRecorded = new CountDownLatch(1);
        var workersStarted = new CountDownLatch(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var full = workers.submit(() -> tx().execute(status -> {
                var decision = scoring.record(owner, first, STATEMENT_PAID_IN_FULL, cutoff).orElseThrow();
                firstRecorded.countDown();
                await(workersStarted);
                return decision;
            }));
            await(firstRecorded);
            var missed = workers.submit(() -> tx().execute(status -> {
                workersStarted.countDown();
                return scoring.record(owner, second, STATEMENT_MINIMUM_MISSED, cutoff).orElseThrow();
            }));
            var duplicate = workers.submit(() -> tx().execute(status -> {
                workersStarted.countDown();
                return scoring.record(owner, first, STATEMENT_PAID_IN_FULL, cutoff).orElseThrow();
            }));
            assertThat(full.get(10, TimeUnit.SECONDS)).isEqualTo(duplicate.get(10, TimeUnit.SECONDS));
            assertThat(missed.get(10, TimeUnit.SECONDS).previousScore()).isEqualTo(100);
            assertThat(currentScore(jdbc, owner)).isEqualTo(95);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private RecordStatementTrustScore.Decision record(UUID customer, UUID cycle, StatementOutcome outcome) {
        return tx().execute(status -> scoring.record(customer, cycle, outcome, cutoff).orElseThrow());
    }

    private UUID customer(int startingScore) {
        return tx().execute(status -> {
            var account = UUID.randomUUID();
            var customer = createCustomer(jdbc, provisioner, account, syntheticMobile(account));
            var score = insertScore(jdbc, customer, startingScore);
            insertHistory(jdbc, score, null, startingScore, "CUSTOMER_REGISTRATION", NOW);
            return customer;
        });
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactions);
    }

    @TestConfiguration
    static class ScoringClock {
        @Bean
        @Primary
        Clock scoringClock() {
            return Clock.fixed(Instant.parse("2090-01-01T00:00:00Z"), ZoneOffset.UTC);
        }
    }
}

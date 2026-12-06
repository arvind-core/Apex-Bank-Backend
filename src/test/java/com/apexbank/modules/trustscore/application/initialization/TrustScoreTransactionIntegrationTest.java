package com.apexbank.modules.trustscore.application.initialization;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.trustscore.application.initialization.TrustScoreTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
class TrustScoreTransactionIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private TrustScoreInitializationService initializationService;

    @Test
    void initializationRequiresExistingTransaction() {

        assertThatThrownBy(() ->
                initializationService.initialize(
                        UUID.randomUUID()
                )
        ).isInstanceOf(
                IllegalTransactionStateException.class
        );
    }

    @Test
    void initializationRejectsReadOnlyTransaction() {

        TransactionTemplate transaction = transaction();

        transaction.setReadOnly(true);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        initializationService.initialize(
                                UUID.randomUUID()
                        )
                )
        )
                .isInstanceOf(
                        IllegalTransactionStateException.class
                )
                .hasMessageContaining("writable transaction");
    }

    @Test
    void commitsScoreAndHistoryTogether() {

        UUID accountId = UUID.randomUUID();

        UUID customerId = prepareCommittedCustomer(
                accountId,
                60
        );

        try {

            UUID scoreId = transaction().execute(status ->
                    initializationService.initialize(customerId)
            );

            assertThat(scoreId).isNotNull();

            assertThat(scoreCount(jdbc, customerId))
                    .isEqualTo(1L);

            assertThat(historyCount(jdbc, scoreId))
                    .isEqualTo(1L);

            assertThat(currentScore(jdbc, customerId))
                    .isEqualTo(60);

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void callerRollbackRemovesScoreAndHistory() {

        UUID accountId = UUID.randomUUID();

        UUID customerId = prepareCommittedCustomer(
                accountId,
                60
        );

        try {

            UUID scoreId = transaction().execute(status -> {

                UUID initializedScore =
                        initializationService.initialize(
                                customerId
                        );

                assertThat(scoreCount(jdbc, customerId))
                        .isEqualTo(1L);

                assertThat(historyCount(jdbc, initializedScore))
                        .isEqualTo(1L);

                status.setRollbackOnly();

                return initializedScore;
            });

            assertThat(scoreId).isNotNull();

            assertThat(scoreCount(jdbc, customerId))
                    .isZero();

            assertThat(historyCount(jdbc, scoreId))
                    .isZero();

            assertThat(customerCount(accountId))
                    .isEqualTo(1L);

            assertThat(preferenceCount(customerId))
                    .isEqualTo(1L);

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void rollsBackTogetherWithCustomerIdentityProvisioning() {

        UUID accountId = UUID.randomUUID();

        ProvisionedIds ids = transaction().execute(status -> {

            insertConfiguration(jdbc, 45);

            UUID customerId = createCustomer(
                    jdbc,
                    provisioner,
                    accountId,
                    "9876543210"
            );

            UUID scoreId = initializationService.initialize(
                    customerId
            );

            assertThat(accountCount(accountId))
                    .isEqualTo(1L);

            assertThat(customerCount(accountId))
                    .isEqualTo(1L);

            assertThat(preferenceCount(customerId))
                    .isEqualTo(1L);

            assertThat(scoreCount(jdbc, customerId))
                    .isEqualTo(1L);

            assertThat(historyCount(jdbc, scoreId))
                    .isEqualTo(1L);

            status.setRollbackOnly();

            return new ProvisionedIds(
                    customerId,
                    scoreId
            );
        });

        assertThat(ids).isNotNull();

        assertThat(accountCount(accountId))
                .isZero();

        assertThat(customerCount(accountId))
                .isZero();

        assertThat(preferenceCount(ids.customerId()))
                .isZero();

        assertThat(scoreCount(jdbc, ids.customerId()))
                .isZero();

        assertThat(historyCount(jdbc, ids.scoreId()))
                .isZero();
    }

    @Test
    void historyInsertionFailureRollsBackCurrentScore() {

        UUID accountId = UUID.randomUUID();

        UUID customerId = prepareCommittedCustomer(
                accountId,
                60
        );

        try {

            long historyBefore = totalHistoryCount();

            assertSqlState(
                    () -> transaction()
                            .executeWithoutResult(status -> {

                                // Test-only transactional constraint.
                                // Existing rows are not validated,
                                // but new initialization rows are rejected.
                                jdbc.sql("""
                                        ALTER TABLE trust_score_history
                                        ADD CONSTRAINT
                                            chk_test_reject_initial_history
                                        CHECK (
                                            reason <>
                                                'CUSTOMER_REGISTRATION'
                                        )
                                        NOT VALID
                                        """)
                                        .update();

                                initializationService.initialize(
                                        customerId
                                );
                            }),
                    "23514"
            );

            assertThat(scoreCount(jdbc, customerId))
                    .isZero();

            assertThat(totalHistoryCount())
                    .isEqualTo(historyBefore);

            assertThat(customerCount(accountId))
                    .isEqualTo(1L);

            // Verify that the temporary constraint
            // was also rolled back.
            assertThat(jdbc.sql("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM pg_constraint
                        WHERE conname =
                            'chk_test_reject_initial_history'
                    )
                    """)
                    .query(Boolean.class)
                    .single())
                    .isFalse();

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void duplicateInitializationPreservesCommittedRecords() {

        UUID accountId = UUID.randomUUID();

        UUID customerId = prepareCommittedCustomer(
                accountId,
                45
        );

        try {

            UUID scoreId = transaction().execute(status ->
                    initializationService.initialize(
                            customerId
                    )
            );

            assertThatThrownBy(() ->
                    transaction().executeWithoutResult(status ->
                            initializationService.initialize(
                                    customerId
                            )
                    )
            )
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already initialized");

            assertThat(scoreCount(jdbc, customerId))
                    .isEqualTo(1L);

            assertThat(historyCount(jdbc, scoreId))
                    .isEqualTo(1L);

            assertThat(currentScore(jdbc, customerId))
                    .isEqualTo(45);

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void configurationChangesAffectOnlyFutureInitializations() {

        UUID firstAccount = UUID.randomUUID();

        UUID secondAccount = UUID.randomUUID();

        UUID firstCustomer = prepareCommittedCustomer(
                firstAccount,
                25
        );

        try {

            UUID firstScore = transaction().execute(status ->
                    initializationService.initialize(
                            firstCustomer
                    )
            );

            // Commit the new configuration independently.
            transaction().executeWithoutResult(status ->
                    updateInitialScore(jdbc, 80)
            );

            UUID secondCustomer =
                    transaction().execute(status ->
                            createCustomer(
                                    jdbc,
                                    provisioner,
                                    secondAccount,
                                    "8765432109"
                            )
                    );

            UUID secondScore = transaction().execute(status ->
                    initializationService.initialize(
                            secondCustomer
                    )
            );

            assertThat(currentScore(jdbc, firstCustomer))
                    .isEqualTo(25);

            assertThat(currentScore(jdbc, secondCustomer))
                    .isEqualTo(80);

            assertThat(initialHistoryScore(firstScore))
                    .isEqualTo(25);

            assertThat(initialHistoryScore(secondScore))
                    .isEqualTo(80);

            assertThat(historyCount(jdbc, firstScore))
                    .isEqualTo(1L);

            assertThat(historyCount(jdbc, secondScore))
                    .isEqualTo(1L);

        } finally {

            transaction().executeWithoutResult(status -> {

                cleanupCustomerGraph(jdbc, firstAccount);

                cleanupCustomerGraph(jdbc, secondAccount);

                cleanupConfiguration(jdbc);
            });
        }
    }

    @Test
    void concurrentInitializationAllowsExactlyOneWinner()
            throws Exception {

        UUID accountId = UUID.randomUUID();

        UUID customerId = prepareCommittedCustomer(
                accountId,
                55
        );

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        CompletableFuture<Void> start =
                new CompletableFuture<>();

        CompletableFuture<Integer> competingPid =
                new CompletableFuture<>();

        try {

            Future<UUID> competingResult =
                    executor.submit(() -> {

                        await(start);

                        return transaction().execute(status -> {

                            jdbc.sql("""
                                    SET LOCAL statement_timeout
                                        = '25s'
                                    """)
                                    .update();

                            competingPid.complete(
                                    backendPid()
                            );

                            return initializationService
                                    .initialize(customerId);
                        });
                    });

            UUID winningScore =
                    transaction().execute(status -> {

                        int winningPid = backendPid();

                        UUID scoreId = initializationService
                                .initialize(customerId);

                        // The current score and history exist
                        // but have not yet been committed.
                        assertThat(scoreCount(jdbc, customerId))
                                .isEqualTo(1L);

                        start.complete(null);

                        int otherPid = await(competingPid);

                        assertThat(otherPid)
                                .isNotEqualTo(winningPid);

                        // Confirm that PostgreSQL has blocked the
                        // competing transaction before allowing
                        // the winning transaction to commit.
                        awaitBlocked(
                                winningPid,
                                otherPid
                        );

                        return scoreId;
                    });

            assertThat(winningScore).isNotNull();

            assertThatThrownBy(() ->
                    competingResult.get(
                            30,
                            TimeUnit.SECONDS
                    )
            )
                    .isInstanceOfSatisfying(
                            ExecutionException.class,
                            exception -> {

                                assertThat(exception.getCause())
                                        .isInstanceOf(
                                                DataIntegrityViolationException.class
                                        );

                                DataIntegrityViolationException failure =
                                        (DataIntegrityViolationException)
                                                exception.getCause();

                                assertSqlState(
                                        failure,
                                        "23505"
                                );

                                assertThat(
                                        failure.getMostSpecificCause()
                                                .getMessage()
                                ).contains(
                                        "uk_trust_score_customer_id"
                                );
                            }
                    );

            assertThat(scoreCount(jdbc, customerId))
                    .isEqualTo(1L);

            assertThat(historyCount(jdbc, winningScore))
                    .isEqualTo(1L);

            assertThat(currentScore(jdbc, customerId))
                    .isEqualTo(55);

            assertThat(initialHistoryScore(winningScore))
                    .isEqualTo(55);

        } finally {

            start.cancel(false);

            executor.shutdownNow();

            if (!executor.awaitTermination(
                    30,
                    TimeUnit.SECONDS
            )) {
                throw new IllegalStateException(
                        "Concurrency test worker did not terminate"
                );
            }

            cleanup(accountId);
        }
    }

    private UUID prepareCommittedCustomer(
            UUID accountId,
            int initialScore
    ) {

        return transaction().execute(status -> {

            insertConfiguration(jdbc, initialScore);

            return createCustomer(
                    jdbc,
                    provisioner,
                    accountId,
                    "9876543210"
            );
        });
    }

    private TransactionTemplate transaction() {

        return new TransactionTemplate(
                transactionManager
        );
    }

    private int backendPid() {

        return jdbc.sql("""
                SELECT pg_backend_pid()
                """)
                .query(Integer.class)
                .single();
    }

    private void awaitBlocked(
            int blockingPid,
            int blockedPid
    ) {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() < deadline) {

            boolean blocked = jdbc.sql("""
                    SELECT :blockingPid = ANY(
                        pg_blocking_pids(:blockedPid)
                    )
                    """)
                    .param("blockingPid", blockingPid)
                    .param("blockedPid", blockedPid)
                    .query(Boolean.class)
                    .single();

            if (blocked) {
                return;
            }

            try {

                Thread.sleep(25);

            } catch (InterruptedException exception) {

                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Concurrency observation interrupted",
                        exception
                );
            }
        }

        throw new AssertionError(
                "Expected PostgreSQL to block the competing "
                        + "Trust Score insertion"
        );
    }

    private static <T> T await(Future<T> future) {

        try {

            return future.get(
                    10,
                    TimeUnit.SECONDS
            );

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Concurrency test interrupted",
                    exception
            );

        } catch (
                ExecutionException
                | TimeoutException exception
        ) {

            throw new IllegalStateException(
                    "Concurrency coordination failed",
                    exception
            );
        }
    }

    private long accountCount(UUID accountId) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM user_account
                WHERE id = :id
                """)
                .param("id", accountId)
                .query(Long.class)
                .single();
    }

    private long customerCount(UUID accountId) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM customer
                WHERE user_account_id = :id
                """)
                .param("id", accountId)
                .query(Long.class)
                .single();
    }

    private long preferenceCount(UUID customerId) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM customer_preferences
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .query(Long.class)
                .single();
    }

    private long totalHistoryCount() {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM trust_score_history
                """)
                .query(Long.class)
                .single();
    }

    private int initialHistoryScore(UUID scoreId) {

        return jdbc.sql("""
                SELECT new_score
                FROM trust_score_history
                WHERE trust_score_id = :id
                  AND previous_score IS NULL
                """)
                .param("id", scoreId)
                .query(Integer.class)
                .single();
    }

    private void cleanup(UUID accountId) {

        transaction().executeWithoutResult(status -> {

            cleanupCustomerGraph(jdbc, accountId);

            cleanupConfiguration(jdbc);
        });
    }

    private record ProvisionedIds(
            UUID customerId,
            UUID scoreId
    ) {
    }
}
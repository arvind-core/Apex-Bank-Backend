package com.apexbank.modules.idempotency.application.execution;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class IdempotencyTransactionIntegrationTest {

    private static final Duration RETENTION =
            Duration.ofMinutes(10);

    private final UUID challengeReference = UUID.randomUUID();

    private final UUID authenticatedOwner = UUID.randomUUID();

    private final UUID firstBusinessResult = UUID.randomUUID();

    private final UUID secondBusinessResult = UUID.randomUUID();

    private final String key = UUID.randomUUID().toString();

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private IdempotencyService service;

    @AfterEach
    void cleanUp() {
        transaction().executeWithoutResult(status -> {
            jdbc.sql("""
                    DELETE FROM idempotency_record
                    WHERE registration_challenge_reference = :reference
                       OR user_account_id = :owner
                    """)
                    .param("reference", challengeReference)
                    .param("owner", authenticatedOwner)
                    .update();

            jdbc.sql("""
                    DELETE FROM user_account
                    WHERE id IN (:owner, :first, :second)
                    """)
                    .param("owner", authenticatedOwner)
                    .param("first", firstBusinessResult)
                    .param("second", secondBusinessResult)
                    .update();
        });
    }

    // ---------------------------------------------------------
    // Transaction atomicity
    // ---------------------------------------------------------

    @Test
    void businessFailureRollsBackClaimAndBusinessChanges() {
        IllegalStateException businessFailure =
                new IllegalStateException(
                        "Simulated business failure"
                );

        assertThatThrownBy(() -> execute(
                registrationScope(),
                fingerprint(100),
                () -> {
                    createBusinessResult(firstBusinessResult);

                    assertThat(countRecords()).isEqualTo(1L);
                    assertThat(accountCount(firstBusinessResult))
                            .isEqualTo(1L);

                    throw businessFailure;
                }
        )).isSameAs(businessFailure);

        assertNothingCommitted();

        // The same key remains available after rollback.
        assertSuccessfulRetry(fingerprint(100));
    }

    @Test
    void callerRollbackRemovesCompletedRecordAndBusinessResult() {
        var rolledBackResult = transaction().execute(status -> {
            var result = service.execute(
                    registrationScope(),
                    key,
                    fingerprint(100),
                    RETENTION,
                    () -> createBusinessResult(firstBusinessResult)
            );

            assertThat(result.replayed()).isFalse();

            assertThat(result.resultReference())
                    .isEqualTo(firstBusinessResult);

            assertThat(countRecords()).isEqualTo(1L);

            assertThat(storedStatus())
                    .isEqualTo("COMPLETED");

            assertThat(accountCount(firstBusinessResult))
                    .isEqualTo(1L);

            status.setRollbackOnly();

            return result;
        });

        assertThat(rolledBackResult).isNotNull();

        assertNothingCommitted();

        assertSuccessfulRetry(fingerprint(100));
    }

    @Test
    void catchingBusinessFailureDoesNotAllowCallerToCommit() {
        IllegalStateException businessFailure =
                new IllegalStateException(
                        "Simulated caught business failure"
                );

        assertThatThrownBy(() ->
                transaction().executeWithoutResult(status -> {

                    assertThatThrownBy(() -> service.execute(
                            registrationScope(),
                            key,
                            fingerprint(100),
                            RETENTION,
                            () -> {
                                createBusinessResult(
                                        firstBusinessResult
                                );

                                throw businessFailure;
                            }
                    )).isSameAs(businessFailure);

                    assertThat(status.isRollbackOnly()).isTrue();

                    // The caller intentionally catches the
                    // exception and attempts to return normally.
                })
        ).isInstanceOf(UnexpectedRollbackException.class);

        assertNothingCommitted();

        assertSuccessfulRetry(fingerprint(100));
    }

    @Test
    void databaseFailureRollsBackClaimAndBusinessChanges() {
        assertThatThrownBy(() -> execute(
                registrationScope(),
                fingerprint(100),
                () -> {
                    createBusinessResult(firstBusinessResult);

                    // Force an actual PostgreSQL primary-key
                    // violation inside the business transaction.
                    createBusinessResult(firstBusinessResult);

                    return firstBusinessResult;
                }
        ))
                .isInstanceOfSatisfying(
                        DataIntegrityViolationException.class,
                        exception -> {
                            Throwable cause =
                                    exception.getMostSpecificCause();

                            assertThat(cause)
                                    .isInstanceOf(SQLException.class);

                            assertThat(
                                    ((SQLException) cause).getSQLState()
                            ).isEqualTo("23505");
                        }
                );

        assertNothingCommitted();

        assertSuccessfulRetry(fingerprint(100));
    }

    @Test
    void missingBusinessResultRollsBackAllChanges() {
        assertThatThrownBy(() -> execute(
                registrationScope(),
                fingerprint(100),
                () -> {
                    createBusinessResult(firstBusinessResult);

                    return null;
                }
        )).isInstanceOfAny(
                NullPointerException.class,
                IllegalStateException.class
        );

        assertNothingCommitted();

        assertSuccessfulRetry(fingerprint(100));
    }

    // ---------------------------------------------------------
    // Retention validation
    // ---------------------------------------------------------

    @ParameterizedTest
    @ValueSource(longs = {
            -1L,
            0L,
            1L,
            999L
    })
    void invalidRetentionIsRejectedBeforeBusinessExecution(
            long retentionNanoseconds
    ) {
        assertThatThrownBy(() ->
                transaction().execute(status ->
                        service.execute(
                                registrationScope(),
                                key,
                                fingerprint(100),
                                Duration.ofNanos(
                                        retentionNanoseconds
                                ),
                                this::unexpectedBusinessExecution
                        )
                )
        ).isInstanceOf(IllegalArgumentException.class);

        assertNothingCommitted();
    }

    // ---------------------------------------------------------
    // PostgreSQL concurrency
    // ---------------------------------------------------------

    @ParameterizedTest(name = "{0}")
    @EnumSource(ConcurrentScenario.class)
    void overlappingRequestsPreserveTransactionalIdempotency(
            ConcurrentScenario scenario
    ) throws Exception {

        if (scenario == ConcurrentScenario.AUTHENTICATED_REPLAY) {
            transaction().executeWithoutResult(status ->
                    createBusinessResult(authenticatedOwner)
            );
        }

        IdempotencyService.Scope scope =
                scenario == ConcurrentScenario.AUTHENTICATED_REPLAY
                        ? IdempotencyService.Scope.authenticated(
                                authenticatedOwner,
                                "TEST_TRANSFER"
                        )
                        : registrationScope();

        RequestFingerprint originalFingerprint =
                fingerprint(100);

        RequestFingerprint competingFingerprint =
                scenario == ConcurrentScenario.COMMITTED_CONFLICT
                        ? fingerprint(200)
                        : originalFingerprint;

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        CompletableFuture<Void> startCompetingRequest =
                new CompletableFuture<>();

        CompletableFuture<Integer> competingPid =
                new CompletableFuture<>();

        try {
            Future<IdempotencyService.Result> competingResult =
                    executor.submit(() -> {

                        await(startCompetingRequest);

                        return transaction().execute(status -> {

                            configureStatementTimeout();

                            competingPid.complete(backendPid());

                            return service.execute(
                                    scope,
                                    key,
                                    competingFingerprint,
                                    RETENTION,
                                    () -> {
                                        if (scenario !=
                                                ConcurrentScenario
                                                        .ROLLED_BACK_ORIGINAL) {

                                            return unexpectedBusinessExecution();
                                        }

                                        return createBusinessResult(
                                                secondBusinessResult
                                        );
                                    }
                            );
                        });
                    });

            IdempotencyService.Result originalResult =
                    transaction().execute(status -> {

                        configureStatementTimeout();

                        int originalPid = backendPid();

                        IdempotencyService.Result result =
                                service.execute(
                                        scope,
                                        key,
                                        originalFingerprint,
                                        RETENTION,
                                        () -> {
                                            assertThat(countRecords())
                                                    .isEqualTo(1L);

                                            assertThat(storedStatus())
                                                    .isEqualTo(
                                                            "PROCESSING"
                                                    );

                                            return createBusinessResult(
                                                    firstBusinessResult
                                            );
                                        }
                                );

                        assertThat(result.replayed()).isFalse();

                        assertThat(result.resultReference())
                                .isEqualTo(firstBusinessResult);

                        assertThat(storedStatus())
                                .isEqualTo("COMPLETED");

                        assertThat(accountCount(firstBusinessResult))
                                .isEqualTo(1L);

                        // The idempotency record and business
                        // result exist, but are still uncommitted.

                        startCompetingRequest.complete(null);

                        int otherPid = await(competingPid);

                        assertThat(otherPid)
                                .isNotEqualTo(originalPid);

                        awaitBlocked(originalPid, otherPid);

                        // PostgreSQL has confirmed that the second
                        // transaction is waiting for the first.

                        assertThat(competingResult.isDone())
                                .isFalse();

                        if (scenario ==
                                ConcurrentScenario.ROLLED_BACK_ORIGINAL) {
                            status.setRollbackOnly();
                        }

                        return result;
                    });

            assertThat(originalResult).isNotNull();

            switch (scenario) {

                case COMMITTED_REPLAY, AUTHENTICATED_REPLAY -> {

                    IdempotencyService.Result replay =
                            competingResult.get(
                                    30,
                                    TimeUnit.SECONDS
                            );

                    assertThat(replay.replayed()).isTrue();

                    assertThat(replay.resultReference())
                            .isEqualTo(firstBusinessResult);

                    assertThat(accountCount(firstBusinessResult))
                            .isEqualTo(1L);

                    assertThat(accountCount(secondBusinessResult))
                            .isZero();

                    assertCommittedRecord(
                            firstBusinessResult,
                            originalFingerprint
                    );
                }

                case COMMITTED_CONFLICT -> {

                    assertThatThrownBy(() ->
                            competingResult.get(
                                    30,
                                    TimeUnit.SECONDS
                            )
                    )
                            .isInstanceOfSatisfying(
                                    ExecutionException.class,
                                    exception -> assertConflict(
                                            exception.getCause()
                                    )
                            );

                    assertThat(accountCount(firstBusinessResult))
                            .isEqualTo(1L);

                    assertThat(accountCount(secondBusinessResult))
                            .isZero();

                    assertCommittedRecord(
                            firstBusinessResult,
                            originalFingerprint
                    );
                }

                case ROLLED_BACK_ORIGINAL -> {

                    IdempotencyService.Result successfulResult =
                            competingResult.get(
                                    30,
                                    TimeUnit.SECONDS
                            );

                    assertThat(successfulResult.replayed())
                            .isFalse();

                    assertThat(successfulResult.resultReference())
                            .isEqualTo(secondBusinessResult);

                    assertThat(accountCount(firstBusinessResult))
                            .isZero();

                    assertThat(accountCount(secondBusinessResult))
                            .isEqualTo(1L);

                    assertCommittedRecord(
                            secondBusinessResult,
                            competingFingerprint
                    );
                }
            }

            // A third request must replay the actual committed
            // winner, regardless of the earlier transaction outcome.

            UUID committedResult =
                    scenario == ConcurrentScenario.ROLLED_BACK_ORIGINAL
                            ? secondBusinessResult
                            : firstBusinessResult;

            RequestFingerprint committedFingerprint =
                    scenario == ConcurrentScenario.ROLLED_BACK_ORIGINAL
                            ? competingFingerprint
                            : originalFingerprint;

            var finalReplay = execute(
                    scope,
                    committedFingerprint,
                    this::unexpectedBusinessExecution
            );

            assertThat(finalReplay.replayed()).isTrue();

            assertThat(finalReplay.resultReference())
                    .isEqualTo(committedResult);

            assertThat(countRecords()).isEqualTo(1L);

        } finally {
            startCompetingRequest.cancel(false);

            executor.shutdownNow();

            if (!executor.awaitTermination(
                    30,
                    TimeUnit.SECONDS
            )) {
                throw new IllegalStateException(
                        "Concurrency test worker did not terminate"
                );
            }
        }
    }

    // ---------------------------------------------------------
    // Test helpers
    // ---------------------------------------------------------

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    private IdempotencyService.Scope registrationScope() {
        return IdempotencyService.Scope.registration(
                challengeReference
        );
    }

    private RequestFingerprint fingerprint(long value) {
        return RequestFingerprint
                .builder("IDEMPOTENCY_TEST:v1")
                .longValue("value", value)
                .build();
    }

    private IdempotencyService.Result execute(
            IdempotencyService.Scope scope,
            RequestFingerprint fingerprint,
            Supplier<UUID> businessAction
    ) {
        return transaction().execute(status ->
                service.execute(
                        scope,
                        key,
                        fingerprint,
                        RETENTION,
                        businessAction
                )
        );
    }

    private UUID createBusinessResult(UUID id) {
        jdbc.sql("""
                INSERT INTO user_account (
                    id,
                    login_id,
                    password_hash,
                    role,
                    status,
                    created_at,
                    updated_at
                )
                VALUES (
                    :id,
                    :loginId,
                    'test-only-placeholder-hash',
                    'CUSTOMER',
                    'ACTIVE',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .param("id", id)
                .param("loginId", "idem-b3-" + id)
                .update();

        return id;
    }

    private UUID unexpectedBusinessExecution() {
        throw new AssertionError(
                "Business action must not execute"
        );
    }

    private void assertNothingCommitted() {
        assertThat(countRecords()).isZero();

        assertThat(accountCount(firstBusinessResult))
                .isZero();

        assertThat(accountCount(secondBusinessResult))
                .isZero();
    }

    private void assertSuccessfulRetry(
            RequestFingerprint fingerprint
    ) {
        var retry = execute(
                registrationScope(),
                fingerprint,
                () -> createBusinessResult(secondBusinessResult)
        );

        assertThat(retry.replayed()).isFalse();

        assertThat(retry.resultReference())
                .isEqualTo(secondBusinessResult);

        assertThat(accountCount(firstBusinessResult))
                .isZero();

        assertThat(accountCount(secondBusinessResult))
                .isEqualTo(1L);

        assertCommittedRecord(
                secondBusinessResult,
                fingerprint
        );

        var replay = execute(
                registrationScope(),
                fingerprint,
                this::unexpectedBusinessExecution
        );

        assertThat(replay.replayed()).isTrue();

        assertThat(replay.resultReference())
                .isEqualTo(secondBusinessResult);
    }

    private void assertCommittedRecord(
            UUID expectedResult,
            RequestFingerprint expectedFingerprint
    ) {
        assertThat(countRecords()).isEqualTo(1L);

        assertThat(storedStatus()).isEqualTo("COMPLETED");

        UUID result = jdbc.sql("""
                SELECT result_reference
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                   OR user_account_id = :owner
                """)
                .param("reference", challengeReference)
                .param("owner", authenticatedOwner)
                .query(UUID.class)
                .single();

        assertThat(result).isEqualTo(expectedResult);

        String persistedFingerprint = jdbc.sql("""
                SELECT request_fingerprint
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                   OR user_account_id = :owner
                """)
                .param("reference", challengeReference)
                .param("owner", authenticatedOwner)
                .query(String.class)
                .single();

        assertThat(persistedFingerprint)
                .isEqualTo(expectedFingerprint.digest());
    }

    private static void assertConflict(Throwable failure) {
        assertThat(failure)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("IDEMPOTENCY_CONFLICT");

                            assertThat(exception.getStatus())
                                    .isEqualTo(HttpStatus.CONFLICT);
                        }
                );
    }

    private long countRecords() {
        return jdbc.sql("""
                SELECT COUNT(*)
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                   OR user_account_id = :owner
                """)
                .param("reference", challengeReference)
                .param("owner", authenticatedOwner)
                .query(Long.class)
                .single();
    }

    private String storedStatus() {
        return jdbc.sql("""
                SELECT status
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                   OR user_account_id = :owner
                """)
                .param("reference", challengeReference)
                .param("owner", authenticatedOwner)
                .query(String.class)
                .single();
    }

    private long accountCount(UUID id) {
        return jdbc.sql("""
                SELECT COUNT(*)
                FROM user_account
                WHERE id = :id
                """)
                .param("id", id)
                .query(Long.class)
                .single();
    }

    private void configureStatementTimeout() {
        jdbc.sql("""
                SET LOCAL statement_timeout = '25s'
                """)
                .update();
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
                        + "idempotency claim"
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
                    "Concurrency coordination interrupted",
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

    private enum ConcurrentScenario {
        COMMITTED_REPLAY,
        COMMITTED_CONFLICT,
        ROLLED_BACK_ORIGINAL,
        AUTHENTICATED_REPLAY
    }
}
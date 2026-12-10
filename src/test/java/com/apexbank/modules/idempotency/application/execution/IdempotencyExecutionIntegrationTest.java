package com.apexbank.modules.idempotency.application.execution;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.shared.exception.ApexBankException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class IdempotencyExecutionIntegrationTest {

    private static final Duration RETENTION = Duration.ofMinutes(10);

    private final UUID challengeReference = UUID.randomUUID();

    private final UUID businessResult = UUID.randomUUID();

    private final String idempotencyKey = UUID.randomUUID().toString();

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbcClient;

    @AfterEach
    void cleanUp() {
        jdbcClient.sql("""
                        DELETE FROM idempotency_record
                        WHERE registration_challenge_reference = :reference
                        """)
                .param("reference", challengeReference)
                .update();

        jdbcClient.sql("""
                        DELETE FROM user_account
                        WHERE id = :id
                        """)
                .param("id", businessResult)
                .update();
    }

    @Test
    void firstExecutionPersistsBusinessResultAndCompletedRecord() {
        IdempotencyService.Result result = execute(
                idempotencyKey,
                fingerprint(),
                this::createBusinessResult
        );

        assertThat(result.resultReference()).isEqualTo(businessResult);
        assertThat(result.replayed()).isFalse();

        assertThat(countRecords()).isEqualTo(1L);
        assertThat(countBusinessResults()).isEqualTo(1L);

        String status = jdbcClient.sql("""
                        SELECT status
                        FROM idempotency_record
                        WHERE registration_challenge_reference = :reference
                        """)
                .param("reference", challengeReference)
                .query(String.class)
                .single();

        assertThat(status).isEqualTo("COMPLETED");

        UUID persistedResult = jdbcClient.sql("""
                        SELECT result_reference
                        FROM idempotency_record
                        WHERE registration_challenge_reference = :reference
                        """)
                .param("reference", challengeReference)
                .query(UUID.class)
                .single();

        assertThat(persistedResult).isEqualTo(businessResult);
    }

    @Test
    void identicalRequestReplaysOriginalResultWithoutExecutingAgain() {
        IdempotencyService.Result original = execute(
                idempotencyKey,
                fingerprint(),
                this::createBusinessResult
        );

        IdempotencyService.Result replay = execute(
                idempotencyKey,
                fingerprint(),
                this::unexpectedBusinessExecution
        );

        assertThat(original.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();

        assertThat(replay.resultReference())
                .isEqualTo(original.resultReference());

        assertThat(countRecords()).isEqualTo(1L);
        assertThat(countBusinessResults()).isEqualTo(1L);
    }

    @Test
    void sameKeyWithDifferentFingerprintProducesConflict() {
        execute(
                idempotencyKey,
                fingerprint(),
                this::createBusinessResult
        );

        RequestFingerprint differentFingerprint = RequestFingerprint
                .builder("REGISTRATION_COMPLETION:v2")
                .uuid("verificationChallengeId", challengeReference)
                .build();

        assertThatThrownBy(() -> execute(
                idempotencyKey,
                differentFingerprint,
                this::unexpectedBusinessExecution
        ))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("IDEMPOTENCY_CONFLICT");

                            assertThat(exception.getStatus())
                                    .isEqualTo(HttpStatus.CONFLICT);
                        }
                );

        assertThat(countRecords()).isEqualTo(1L);
        assertThat(countBusinessResults()).isEqualTo(1L);

        IdempotencyService.Result replay = execute(
                idempotencyKey,
                fingerprint(),
                this::unexpectedBusinessExecution
        );

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.resultReference()).isEqualTo(businessResult);
    }

    @Test
    void executionRequiresExistingTransaction() {
        assertThatThrownBy(() -> idempotencyService.execute(
                scope(),
                idempotencyKey,
                fingerprint(),
                RETENTION,
                this::unexpectedBusinessExecution
        ))
                .isInstanceOf(IllegalTransactionStateException.class);

        assertThat(countRecords()).isZero();
        assertThat(countBusinessResults()).isZero();
    }

    @Test
    void readOnlyTransactionIsRejectedBeforeBusinessExecution() {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.setReadOnly(true);

        assertThatThrownBy(() -> transaction.execute(status ->
                idempotencyService.execute(
                        scope(),
                        idempotencyKey,
                        fingerprint(),
                        RETENTION,
                        this::unexpectedBusinessExecution
                )
        ))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessage(
                        "Idempotency execution requires an existing writable transaction"
                );

        assertThat(countRecords()).isZero();
        assertThat(countBusinessResults()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            " leading",
            "trailing ",
            "internal space",
            "invalid/key",
            "invalid:key"
    })
    void invalidKeysAreRejectedBeforeBusinessExecution(String key) {
        assertThatThrownBy(() -> execute(
                key,
                fingerprint(),
                this::unexpectedBusinessExecution
        ))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("VALIDATION_FAILED");

                            assertThat(exception.getStatus())
                                    .isEqualTo(HttpStatus.BAD_REQUEST);
                        }
                );

        assertThat(countRecords()).isZero();
        assertThat(countBusinessResults()).isZero();
    }

    @Test
    void oversizedKeyIsRejected() {
        assertThatThrownBy(() -> execute(
                "a".repeat(129),
                fingerprint(),
                this::unexpectedBusinessExecution
        ))
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("VALIDATION_FAILED");

                            assertThat(exception.getStatus())
                                    .isEqualTo(HttpStatus.BAD_REQUEST);
                        }
                );

        assertThat(countRecords()).isZero();
        assertThat(countBusinessResults()).isZero();
    }

    @Test
    void maximumLengthKeyIsAccepted() {
        IdempotencyService.Result result = execute(
                "a".repeat(128),
                fingerprint(),
                this::createBusinessResult
        );

        assertThat(result.replayed()).isFalse();
        assertThat(result.resultReference()).isEqualTo(businessResult);

        assertThat(countRecords()).isEqualTo(1L);
        assertThat(countBusinessResults()).isEqualTo(1L);
    }

    private IdempotencyService.Scope scope() {
        return IdempotencyService.Scope.registration(
                challengeReference
        );
    }

    private RequestFingerprint fingerprint() {
        return RequestFingerprint
                .builder("REGISTRATION_COMPLETION:v1")
                .uuid("verificationChallengeId", challengeReference)
                .build();
    }

    private IdempotencyService.Result execute(
            String key,
            RequestFingerprint fingerprint,
            Supplier<UUID> businessAction
    ) {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        return transaction.execute(status ->
                idempotencyService.execute(
                        scope(),
                        key,
                        fingerprint,
                        RETENTION,
                        businessAction
                )
        );
    }

    private UUID createBusinessResult() {
        jdbcClient.sql("""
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
                .param("id", businessResult)
                .param("loginId", "idem-test-" + businessResult)
                .update();

        return businessResult;
    }

    private UUID unexpectedBusinessExecution() {
        throw new AssertionError(
                "Business action must not execute"
        );
    }

    private long countRecords() {
        return jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM idempotency_record
                        WHERE registration_challenge_reference = :reference
                        """)
                .param("reference", challengeReference)
                .query(Long.class)
                .single();
    }

    private long countBusinessResults() {
        return jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM user_account
                        WHERE id = :id
                        """)
                .param("id", businessResult)
                .query(Long.class)
                .single();
    }
}
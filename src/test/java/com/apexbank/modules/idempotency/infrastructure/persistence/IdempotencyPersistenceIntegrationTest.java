package com.apexbank.modules.idempotency.infrastructure.persistence;

import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.idempotency.domain.record.IdempotencyRecord;
import com.apexbank.shared.exception.ApexBankException;

import jakarta.persistence.EntityManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class IdempotencyPersistenceIntegrationTest {

    private static final Duration RETENTION =
            Duration.ofMinutes(10);

    private static final String REGISTRATION_OPERATION =
            "REGISTRATION_COMPLETION";

    private static final String TRANSFER_OPERATION =
            "TEST_TRANSFER";

    private static final String RAW_KEY_DIGEST =
            "a".repeat(64);

    private static final String RAW_FINGERPRINT =
            "b".repeat(64);

    private final UUID ownerA = UUID.randomUUID();

    private final UUID ownerB = UUID.randomUUID();

    private final UUID challengeA = UUID.randomUUID();

    private final UUID challengeB = UUID.randomUUID();

    private final String key = UUID.randomUUID().toString();

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private IdempotencyService service;

    @Autowired
    private EntityManager entityManager;

    @AfterEach
    void cleanUp() {
        transaction().executeWithoutResult(status -> {
            jdbc.sql("""
                    DELETE FROM idempotency_record
                    WHERE user_account_id IN (:ownerA, :ownerB)
                       OR registration_challenge_reference
                          IN (:challengeA, :challengeB)
                    """)
                    .param("ownerA", ownerA)
                    .param("ownerB", ownerB)
                    .param("challengeA", challengeA)
                    .param("challengeB", challengeB)
                    .update();

            jdbc.sql("""
                    DELETE FROM otp_challenge
                    WHERE challenge_reference
                          IN (:challengeA, :challengeB)
                    """)
                    .param("challengeA", challengeA)
                    .param("challengeB", challengeB)
                    .update();

            jdbc.sql("""
                    DELETE FROM user_account
                    WHERE id IN (:ownerA, :ownerB)
                    """)
                    .param("ownerA", ownerA)
                    .param("ownerB", ownerB)
                    .update();
        });
    }

    // ---------------------------------------------------------
    // Migration and schema
    // ---------------------------------------------------------

    @Test
    void flywayV10MigrationAndRequiredIndexesExist() {
        assertThat(jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM flyway_schema_history
                    WHERE version = '10'
                      AND script =
                          'V10__create_idempotency_record_table.sql'
                      AND success = true
                )
                """)
                .query(Boolean.class)
                .single()).isTrue();

        assertThat(jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM pg_index
                    WHERE indexrelid =
                        'uk_idempotency_record_scope'::regclass
                      AND indisunique
                      AND indnullsnotdistinct
                      AND indisvalid
                )
                """)
                .query(Boolean.class)
                .single()).isTrue();

        String expiryIndex = jdbc.sql("""
                SELECT pg_get_indexdef(indexrelid)
                FROM pg_index
                WHERE indexrelid =
                    'idx_idempotency_record_expires_at'::regclass
                  AND indisvalid
                """)
                .query(String.class)
                .single();

        assertThat(expiryIndex).contains("(expires_at)");
    }

    @Test
    void schemaMatchesExpectedDefinition() {
        Map<String, String> columns = jdbc.sql("""
                SELECT column_name, udt_name, is_nullable
                FROM information_schema.columns
                WHERE table_schema = 'public'
                  AND table_name = 'idempotency_record'
                """)
                .query((rs, rowNum) -> Map.entry(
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

        assertThat(columns).containsExactlyInAnyOrderEntriesOf(
                Map.ofEntries(
                        Map.entry("id", "uuid:NO"),
                        Map.entry("user_account_id", "uuid:YES"),
                        Map.entry(
                                "registration_challenge_reference",
                                "uuid:YES"
                        ),
                        Map.entry("operation_type", "varchar:NO"),
                        Map.entry(
                                "idempotency_key_digest",
                                "varchar:NO"
                        ),
                        Map.entry(
                                "request_fingerprint",
                                "varchar:NO"
                        ),
                        Map.entry("status", "varchar:NO"),
                        Map.entry("result_reference", "uuid:YES"),
                        Map.entry("result_snapshot", "text:YES"),
                        Map.entry("created_at", "timestamptz:NO"),
                        Map.entry("updated_at", "timestamptz:NO"),
                        Map.entry("expires_at", "timestamptz:NO")
                )
        );
    }

    // ---------------------------------------------------------
    // Database-enforced integrity
    // ---------------------------------------------------------

    @Test
    void databaseRejectsDuplicateRegistrationScope() {
        assertSqlState(() ->
                transaction().executeWithoutResult(status -> {
                    insertProcessing(
                            null,
                            challengeA,
                            REGISTRATION_OPERATION,
                            RAW_KEY_DIGEST,
                            RAW_FINGERPRINT
                    );

                    insertProcessing(
                            null,
                            challengeA,
                            REGISTRATION_OPERATION,
                            RAW_KEY_DIGEST,
                            "c".repeat(64)
                    );

                    status.setRollbackOnly();
                }),
                "23505"
        );

        assertThat(countRecords()).isZero();
    }

    @Test
    void databaseRejectsDuplicateAuthenticatedScope() {
        assertSqlState(() ->
                transaction().executeWithoutResult(status -> {
                    createAccount(ownerA);

                    insertProcessing(
                            ownerA,
                            null,
                            TRANSFER_OPERATION,
                            RAW_KEY_DIGEST,
                            RAW_FINGERPRINT
                    );

                    insertProcessing(
                            ownerA,
                            null,
                            TRANSFER_OPERATION,
                            RAW_KEY_DIGEST,
                            "c".repeat(64)
                    );

                    status.setRollbackOnly();
                }),
                "23505"
        );

        assertThat(countRecords()).isZero();
    }

    @Test
    void databaseRejectsNonexistentAuthenticatedOwner() {
        assertSqlState(() ->
                transaction().executeWithoutResult(status -> {
                    insertProcessing(
                            ownerA,
                            null,
                            TRANSFER_OPERATION,
                            RAW_KEY_DIGEST,
                            RAW_FINGERPRINT
                    );

                    status.setRollbackOnly();
                }),
                "23503"
        );

        assertThat(countRecords()).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidDatabaseStates")
    void databaseRejectsInvalidPersistedState(
            String assignment,
            String expectedSqlState
    ) {
        assertSqlState(() ->
                transaction().executeWithoutResult(status -> {
                    createAccount(ownerA);

                    UUID recordId = insertProcessing(
                            null,
                            challengeA,
                            REGISTRATION_OPERATION,
                            RAW_KEY_DIGEST,
                            RAW_FINGERPRINT
                    );

                    // All assignment fragments are fixed,
                    // test-controlled constants.
                    JdbcClient.StatementSpec statement =
                            jdbc.sql(
                                    "UPDATE idempotency_record SET "
                                            + assignment
                                            + " WHERE id = :id"
                            )
                            .param("id", recordId);

                    if (assignment.contains(":owner")) {
                        statement.param("owner", ownerA);
                    }

                    statement.update();

                    status.setRollbackOnly();
                }),
                expectedSqlState
        );

        assertThat(countRecords()).isZero();
    }

    private static Stream<Arguments> invalidDatabaseStates() {
        return Stream.of(
                // Ownership
                Arguments.of(
                        "registration_challenge_reference = NULL",
                        "23514"
                ),
                Arguments.of(
                        "user_account_id = :owner",
                        "23514"
                ),
                Arguments.of(
                        "operation_type = 'TEST_TRANSFER'",
                        "23514"
                ),
                Arguments.of(
                        "user_account_id = :owner, "
                                + "registration_challenge_reference = NULL",
                        "23514"
                ),

                // Operation type
                Arguments.of(
                        "user_account_id = :owner, "
                                + "registration_challenge_reference = NULL, "
                                + "operation_type = 'lowercase'",
                        "23514"
                ),
                Arguments.of(
                        "user_account_id = :owner, "
                                + "registration_challenge_reference = NULL, "
                                + "operation_type = ''",
                        "23514"
                ),

                // Digest and fingerprint format
                Arguments.of(
                        "idempotency_key_digest = repeat('A', 64)",
                        "23514"
                ),
                Arguments.of(
                        "idempotency_key_digest = 'a'",
                        "23514"
                ),
                Arguments.of(
                        "request_fingerprint = repeat('z', 64)",
                        "23514"
                ),
                Arguments.of(
                        "request_fingerprint = 'b'",
                        "23514"
                ),

                // State and result consistency
                Arguments.of(
                        "status = 'UNKNOWN'",
                        "23514"
                ),
                Arguments.of(
                        "status = 'COMPLETED'",
                        "23514"
                ),
                Arguments.of(
                        "result_reference = id",
                        "23514"
                ),

                // Finite timestamps and timestamp ordering
                Arguments.of(
                        "created_at = 'infinity'::timestamptz",
                        "23514"
                ),
                Arguments.of(
                        "updated_at = '-infinity'::timestamptz",
                        "23514"
                ),
                Arguments.of(
                        "expires_at = 'infinity'::timestamptz",
                        "23514"
                ),
                Arguments.of(
                        "updated_at = created_at - INTERVAL '1 second'",
                        "23514"
                ),
                Arguments.of(
                        "expires_at = updated_at",
                        "23514"
                ),

                // Required columns
                Arguments.of(
                        "idempotency_key_digest = NULL",
                        "23502"
                ),
                Arguments.of(
                        "request_fingerprint = NULL",
                        "23502"
                ),
                Arguments.of(
                        "status = NULL",
                        "23502"
                ),
                Arguments.of(
                        "expires_at = NULL",
                        "23502"
                )
        );
    }

    // ---------------------------------------------------------
    // Scope isolation and security
    // ---------------------------------------------------------

    @Test
    void identicalKeysRemainIsolatedAcrossScopes() {
        transaction().executeWithoutResult(status -> {
            createAccount(ownerA);
            createAccount(ownerB);
        });

        List<IdempotencyService.Scope> scopes = List.of(
                IdempotencyService.Scope.authenticated(
                        ownerA,
                        TRANSFER_OPERATION
                ),
                IdempotencyService.Scope.authenticated(
                        ownerB,
                        TRANSFER_OPERATION
                ),
                IdempotencyService.Scope.authenticated(
                        ownerA,
                        "TEST_OTHER_OPERATION"
                ),
                IdempotencyService.Scope.registration(challengeA),
                IdempotencyService.Scope.registration(challengeB)
        );

        RequestFingerprint fingerprint = fingerprint(challengeA);

        List<UUID> results = scopes.stream()
                .map(scope -> {
                    UUID expectedResult = UUID.randomUUID();

                    var result = execute(
                            scope,
                            key,
                            fingerprint,
                            RETENTION,
                            () -> expectedResult
                    );

                    assertThat(result.replayed()).isFalse();
                    assertThat(result.resultReference())
                            .isEqualTo(expectedResult);

                    return result.resultReference();
                })
                .toList();

        assertThat(results).doesNotHaveDuplicates();

        for (int i = 0; i < scopes.size(); i++) {
            var replay = execute(
                    scopes.get(i),
                    key,
                    fingerprint,
                    RETENTION,
                    this::unexpectedBusinessExecution
            );

            assertThat(replay.replayed()).isTrue();
            assertThat(replay.resultReference())
                    .isEqualTo(results.get(i));
        }

        assertThat(countRecords()).isEqualTo(5L);
    }

    @Test
    void keysAreCaseSensitiveAndOnlyDigestsArePersisted() {
        var scope = registrationScope();

        RequestFingerprint fingerprint = fingerprint(challengeA);

        String firstKey = "Request-" + key;
        String secondKey = "request-" + key;

        UUID firstResult = UUID.randomUUID();
        UUID secondResult = UUID.randomUUID();

        var first = execute(
                scope,
                firstKey,
                fingerprint,
                RETENTION,
                () -> firstResult
        );

        var second = execute(
                scope,
                secondKey,
                fingerprint,
                RETENTION,
                () -> secondResult
        );

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isFalse();

        assertThat(first.resultReference()).isEqualTo(firstResult);
        assertThat(second.resultReference()).isEqualTo(secondResult);

        assertThat(countRecords()).isEqualTo(2L);

        List<String> storedDigests = jdbc.sql("""
                SELECT idempotency_key_digest
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .query(String.class)
                .list();

        assertThat(storedDigests)
                .containsExactlyInAnyOrder(
                        sha256(firstKey),
                        sha256(secondKey)
                )
                .doesNotContain(firstKey, secondKey);

        List<String> storedFingerprints = jdbc.sql("""
                SELECT request_fingerprint
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .query(String.class)
                .list();

        assertThat(storedFingerprints)
                .hasSize(2)
                .containsOnly(fingerprint.digest());
    }

    // ---------------------------------------------------------
    // Retention and replay
    // ---------------------------------------------------------

    @Test
    void retentionStartsAtCompletionAndReplayDoesNotExtendIt() {
        UUID resultReference = UUID.randomUUID();

        execute(
                registrationScope(),
                key,
                fingerprint(challengeA),
                RETENTION,
                () -> resultReference
        );

        StoredRecord original = readRegistrationRecord();

        assertThat(original.status()).isEqualTo("COMPLETED");
        assertThat(original.resultReference())
                .isEqualTo(resultReference);

        assertThat(original.updatedAt())
                .isAfterOrEqualTo(original.createdAt());

        assertThat(original.expiresAt())
                .isEqualTo(original.updatedAt().plus(RETENTION));

        // Verify the exact expiry boundary without sleeping.
        transaction().executeWithoutResult(status -> {
            IdempotencyRecord record = entityManager.find(
                    IdempotencyRecord.class,
                    original.id()
            );

            assertThat(record.isExpiredAt(
                    original.expiresAt()
                            .minus(1, ChronoUnit.MICROS)
            )).isFalse();

            assertThat(record.isExpiredAt(
                    original.expiresAt()
            )).isTrue();

            assertThat(record.isExpiredAt(
                    original.expiresAt()
                            .plus(1, ChronoUnit.MICROS)
            )).isTrue();
        });

        var replay = execute(
                registrationScope(),
                key,
                fingerprint(challengeA),
                Duration.ofMinutes(30),
                this::unexpectedBusinessExecution
        );

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.resultReference())
                .isEqualTo(resultReference);

        assertThat(readRegistrationRecord()).isEqualTo(original);
        assertThat(countRecords()).isEqualTo(1L);
    }

    @Test
    void expiredRetainedRecordCannotReplayOrExecuteAgain() {
        execute(
                registrationScope(),
                key,
                fingerprint(challengeA),
                RETENTION,
                UUID::randomUUID
        );

        // Simulate an expired but not yet deleted record.
        // Preserve all database timestamp constraints.
        jdbc.sql("""
                UPDATE idempotency_record
                SET created_at =
                        CURRENT_TIMESTAMP - INTERVAL '30 minutes',
                    updated_at =
                        CURRENT_TIMESTAMP - INTERVAL '20 minutes',
                    expires_at =
                        CURRENT_TIMESTAMP - INTERVAL '10 minutes'
                WHERE registration_challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .update();

        StoredRecord expired = readRegistrationRecord();

        assertThatThrownBy(() -> execute(
                registrationScope(),
                key,
                fingerprint(challengeA),
                RETENTION,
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

        assertThat(readRegistrationRecord()).isEqualTo(expired);
        assertThat(countRecords()).isEqualTo(1L);
    }

    @Test
    void committedProcessingRecordFailsClosed() {
        RequestFingerprint fingerprint = fingerprint(challengeA);

        transaction().executeWithoutResult(status ->
                insertProcessing(
                        null,
                        challengeA,
                        REGISTRATION_OPERATION,
                        sha256(key),
                        fingerprint.digest()
                )
        );

        StoredRecord original = readRegistrationRecord();

        assertThat(original.status()).isEqualTo("PROCESSING");
        assertThat(original.resultReference()).isNull();

        assertThatThrownBy(() -> execute(
                registrationScope(),
                key,
                fingerprint,
                RETENTION,
                this::unexpectedBusinessExecution
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Idempotency record has no completed result");

        assertThat(readRegistrationRecord()).isEqualTo(original);
        assertThat(countRecords()).isEqualTo(1L);
    }

    // ---------------------------------------------------------
    // Independence from OTP challenge cleanup
    // ---------------------------------------------------------

    @Test
    void registrationReplaySurvivesOtpChallengeDeletion() {
        RequestFingerprint fingerprint = fingerprint(challengeA);

        transaction().executeWithoutResult(status ->
                insertVerifiedRegistrationChallenge()
        );

        var original = execute(
                registrationScope(),
                key,
                fingerprint,
                RETENTION,
                () -> {
                    createAccount(ownerA);

                    int updated = jdbc.sql("""
                            UPDATE otp_challenge
                            SET status = 'CONSUMED',
                                consumed_at = CURRENT_TIMESTAMP,
                                updated_at = CURRENT_TIMESTAMP,
                                context_payload = NULL
                            WHERE challenge_reference = :reference
                              AND status = 'VERIFIED'
                            """)
                            .param("reference", challengeA)
                            .update();

                    assertThat(updated).isEqualTo(1);

                    return ownerA;
                }
        );

        assertThat(original.replayed()).isFalse();
        assertThat(original.resultReference()).isEqualTo(ownerA);

        assertThat(jdbc.sql("""
                SELECT status
                FROM otp_challenge
                WHERE challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .query(String.class)
                .single()).isEqualTo("CONSUMED");

        StoredRecord retained = readRegistrationRecord();

        // Simulate OTP cleanup directly.
        int deleted = jdbc.sql("""
                DELETE FROM otp_challenge
                WHERE challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .update();

        assertThat(deleted).isEqualTo(1);

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM otp_challenge
                WHERE challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .query(Long.class)
                .single()).isZero();

        var replay = execute(
                registrationScope(),
                key,
                fingerprint,
                RETENTION,
                this::unexpectedBusinessExecution
        );

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.resultReference()).isEqualTo(ownerA);

        assertThat(readRegistrationRecord()).isEqualTo(retained);
        assertThat(countRecords()).isEqualTo(1L);

        assertThat(jdbc.sql("""
                SELECT COUNT(*)
                FROM user_account
                WHERE id = :id
                """)
                .param("id", ownerA)
                .query(Long.class)
                .single()).isEqualTo(1L);
    }

    // ---------------------------------------------------------
    // Test helpers
    // ---------------------------------------------------------

    private TransactionTemplate transaction() {
        return new TransactionTemplate(transactionManager);
    }

    private IdempotencyService.Scope registrationScope() {
        return IdempotencyService.Scope.registration(challengeA);
    }

    private RequestFingerprint fingerprint(UUID reference) {
        return RequestFingerprint
                .builder("REGISTRATION_COMPLETION:v1")
                .uuid("verificationChallengeId", reference)
                .build();
    }

    private IdempotencyService.Result execute(
            IdempotencyService.Scope scope,
            String idempotencyKey,
            RequestFingerprint fingerprint,
            Duration retention,
            Supplier<UUID> action
    ) {
        return transaction().execute(status ->
                service.execute(
                        scope,
                        idempotencyKey,
                        fingerprint,
                        retention,
                        action
                )
        );
    }

    private UUID unexpectedBusinessExecution() {
        throw new AssertionError(
                "Business action must not execute"
        );
    }

    private void createAccount(UUID accountId) {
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
                .param("id", accountId)
                .param("loginId", "idem-b2-" + accountId)
                .update();
    }

    private UUID insertProcessing(
            UUID owner,
            UUID challenge,
            String operation,
            String keyDigest,
            String fingerprint
    ) {
        UUID id = UUID.randomUUID();

        jdbc.sql("""
                INSERT INTO idempotency_record (
                    id,
                    user_account_id,
                    registration_challenge_reference,
                    operation_type,
                    idempotency_key_digest,
                    request_fingerprint,
                    status,
                    result_reference,
                    created_at,
                    updated_at,
                    expires_at
                )
                VALUES (
                    :id,
                    CAST(:owner AS uuid),
                    CAST(:challenge AS uuid),
                    :operation,
                    :keyDigest,
                    :fingerprint,
                    'PROCESSING',
                    NULL,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP + INTERVAL '10 minutes'
                )
                """)
                .param("id", id)
                .param("owner", owner)
                .param("challenge", challenge)
                .param("operation", operation)
                .param("keyDigest", keyDigest)
                .param("fingerprint", fingerprint)
                .update();

        return id;
    }

    private void insertVerifiedRegistrationChallenge() {
        jdbc.sql("""
                INSERT INTO otp_challenge (
                    id,
                    challenge_reference,
                    user_account_id,
                    purpose,
                    target_email,
                    context_payload,
                    code_hash,
                    status,
                    verified_at,
                    consumed_at,
                    expires_at,
                    attempt_count,
                    request_fingerprint,
                    idempotency_key,
                    created_at,
                    updated_at,
                    last_code_issued_at
                )
                VALUES (
                    :id,
                    :reference,
                    NULL,
                    'REGISTER_CUSTOMER',
                    'idempotency@example.test',
                    CAST('{}' AS jsonb),
                    'test-only-code-hash',
                    'VERIFIED',
                    CURRENT_TIMESTAMP,
                    NULL,
                    CURRENT_TIMESTAMP + INTERVAL '10 minutes',
                    0,
                    NULL,
                    NULL,
                    CURRENT_TIMESTAMP - INTERVAL '1 minute',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP - INTERVAL '1 minute'
                )
                """)
                .param("id", UUID.randomUUID())
                .param("reference", challengeA)
                .update();
    }

    private long countRecords() {
        return jdbc.sql("""
                SELECT COUNT(*)
                FROM idempotency_record
                WHERE user_account_id IN (:ownerA, :ownerB)
                   OR registration_challenge_reference
                      IN (:challengeA, :challengeB)
                """)
                .param("ownerA", ownerA)
                .param("ownerB", ownerB)
                .param("challengeA", challengeA)
                .param("challengeB", challengeB)
                .query(Long.class)
                .single();
    }

    private StoredRecord readRegistrationRecord() {
        return jdbc.sql("""
                SELECT id,
                       idempotency_key_digest,
                       request_fingerprint,
                       status,
                       result_reference,
                       created_at,
                       updated_at,
                       expires_at
                FROM idempotency_record
                WHERE registration_challenge_reference = :reference
                """)
                .param("reference", challengeA)
                .query((rs, rowNum) -> new StoredRecord(
                        rs.getObject("id", UUID.class),
                        rs.getString("idempotency_key_digest"),
                        rs.getString("request_fingerprint"),
                        rs.getString("status"),
                        rs.getObject(
                                "result_reference",
                                UUID.class
                        ),
                        rs.getObject(
                                "created_at",
                                OffsetDateTime.class
                        ).toInstant(),
                        rs.getObject(
                                "updated_at",
                                OffsetDateTime.class
                        ).toInstant(),
                        rs.getObject(
                                "expires_at",
                                OffsetDateTime.class
                        ).toInstant()
                ))
                .single();
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest
                    .getInstance("SHA-256")
                    .digest(
                            value.getBytes(StandardCharsets.UTF_8)
                    );

            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new AssertionError(
                    "SHA-256 must be available",
                    exception
            );
        }
    }

    private static void assertSqlState(
            Runnable operation,
            String expectedSqlState
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        DataIntegrityViolationException.class,
                        exception -> {
                            Throwable cause =
                                    exception.getMostSpecificCause();

                            assertThat(cause)
                                    .isInstanceOf(SQLException.class);

                            SQLException sqlException =
                                    (SQLException) cause;

                            assertThat(sqlException.getSQLState())
                                    .isEqualTo(expectedSqlState);
                        }
                );
    }

    private record StoredRecord(
            UUID id,
            String keyDigest,
            String fingerprint,
            String status,
            UUID resultReference,
            Instant createdAt,
            Instant updatedAt,
            Instant expiresAt
    ) {
    }
}
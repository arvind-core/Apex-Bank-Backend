package com.apexbank.modules.auth.infrastructure.persistence.otp;

import com.apexbank.TestcontainersConfiguration;
import java.sql.SQLException;
import java.sql.Types;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class OtpChallengeIntegrityConstraintsIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    // Required fields

    @ParameterizedTest
    @ValueSource(strings = {
            "id",
            "challenge_reference",
            "purpose",
            "code_hash",
            "status",
            "expires_at",
            "attempt_count",
            "created_at",
            "updated_at"
    })
    void rejectsNullRequiredFields(String column) {
        UUID challengeId = insertChallenge("LOGIN");

        assertConstraintViolation(
                () -> updateChallenge(
                        challengeId,
                        column + " = NULL"
                ),
                "23502"
        );
    }

    // Field, lifecycle and context constraints

    @ParameterizedTest
    @ValueSource(strings = {
            // Field constraints
            "purpose = 'UNKNOWN_PURPOSE'",
            "target_email = NULL",
            "target_email = '   '",
            "code_hash = '   '",
            "attempt_count = -1",
            "status = 'UNKNOWN_STATUS'",

            // Lifecycle constraints
            "verified_at = created_at",
            "consumed_at = created_at",

            "status = 'VERIFIED'",

            """
            status = 'VERIFIED',
            verified_at = created_at,
            consumed_at = created_at
            """,

            """
            status = 'CONSUMED',
            verified_at = created_at
            """,

            """
            status = 'CONSUMED',
            consumed_at = created_at
            """,

            // Timestamp constraints
            "expires_at = created_at",
            "updated_at = created_at - INTERVAL '1 second'",

            """
            status = 'VERIFIED',
            verified_at = created_at - INTERVAL '1 second'
            """,

            """
            status = 'VERIFIED',
            verified_at = updated_at + INTERVAL '1 second'
            """,

            """
            status = 'CONSUMED',
            verified_at = created_at + INTERVAL '2 minutes',
            consumed_at = created_at + INTERVAL '1 minute',
            updated_at = created_at + INTERVAL '3 minutes'
            """,

            """
            status = 'VERIFIED',
            verified_at = expires_at,
            updated_at = expires_at
            """,

            """
            status = 'CONSUMED',
            verified_at = created_at + INTERVAL '1 minute',
            consumed_at = expires_at,
            updated_at = expires_at
            """,

            // JSONB context constraints
            "context_payload = '[]'::JSONB",
            "context_payload = 'null'::JSONB",
            "context_payload = '123'::JSONB",

            // Operation binding constraints
            "request_fingerprint = '   '",
            "idempotency_key = '   '"
    })
    void rejectsInvalidChallengeData(String assignments) {
        UUID challengeId = insertChallenge("LOGIN");

        assertConstraintViolation(
                () -> updateChallenge(
                        challengeId,
                        assignments
                ),
                "23514"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "last_code_issued_at = created_at - INTERVAL '1 second'",

            "last_code_issued_at = updated_at + INTERVAL '1 second'",

            """
            last_code_issued_at = expires_at,
            updated_at = expires_at
            """,

            """
            status = 'VERIFIED',
            verified_at = created_at + INTERVAL '1 minute',
            last_code_issued_at = created_at + INTERVAL '2 minutes',
            updated_at = created_at + INTERVAL '2 minutes'
            """
    })
    void rejectsInvalidCodeIssuanceTimestamps(String assignments) {
        UUID challengeId = insertChallenge("LOGIN");

        assertConstraintViolation(
                () -> updateChallenge(
                        challengeId,
                        assignments
                ),
                "23514"
        );
    }

    // Synthetic recovery constraints

    @ParameterizedTest
    @ValueSource(strings = {
            """
            status = 'VERIFIED',
            verified_at = created_at
            """,
            """
            status = 'CONSUMED',
            verified_at = created_at,
            consumed_at = created_at
            """
    })
    void rejectsSuccessfulSyntheticChallengeState(
            String assignments
    ) {
        UUID challengeId = insertChallenge("FORGOT_PASSWORD");

        assertConstraintViolation(
                () -> updateChallenge(
                        challengeId,
                        assignments
                ),
                "23514"
        );
    }

    // Registration context constraints

    @ParameterizedTest
    @ValueSource(strings = {
            "context_payload = NULL",
            """
            status = 'CONSUMED',
            verified_at = created_at,
            consumed_at = created_at
            """
    })
    void rejectsInvalidRegistrationContext(
            String assignments
    ) {
        UUID challengeId = insertChallenge("REGISTER_CUSTOMER");

        assertConstraintViolation(
                () -> updateChallenge(
                        challengeId,
                        assignments
                ),
                "23514"
        );
    }

    // Positive lifecycle and persistence cases

    @Test
    void permitsValidRegistrationLifecycleAndContextRemoval() {
        UUID challengeId = insertChallenge("REGISTER_CUSTOMER");

        assertThat(updateChallenge(
                challengeId,
                """
                status = 'VERIFIED',
                verified_at = created_at + INTERVAL '1 minute',
                updated_at = created_at + INTERVAL '1 minute',
                expires_at = created_at + INTERVAL '3 minutes'
                """
        )).isEqualTo(1);

        assertThat(updateChallenge(
                challengeId,
                """
                status = 'CONSUMED',
                consumed_at = created_at + INTERVAL '2 minutes',
                updated_at = created_at + INTERVAL '2 minutes',
                context_payload = NULL,
                idempotency_key = 'registration-completion-key'
                """
        )).isEqualTo(1);

        Boolean consumedWithoutContext = jdbcClient.sql("""
                        SELECT status = 'CONSUMED'
                            AND context_payload IS NULL
                            AND user_account_id IS NULL
                        FROM otp_challenge
                        WHERE id = :id
                        """)
                .param("id", challengeId)
                .query(Boolean.class)
                .single();

        assertThat(consumedWithoutContext).isTrue();
    }

    @Test
    void permitsProtectedOperationContextAndBinding() {
        UUID challengeId = insertChallenge("LOGIN");

        assertThat(updateChallenge(
                challengeId,
                """
                purpose = 'UPI_TRANSFER',
                context_payload = '{
                    "amount": 25000.00,
                    "recipient": {
                        "accountId": "test-account"
                    }
                }'::JSONB,
                request_fingerprint = 'test-request-fingerprint',
                idempotency_key = 'test-idempotency-key',
                attempt_count = 2
                """
        )).isEqualTo(1);

        Boolean contextPreserved = jdbcClient.sql("""
                        SELECT context_payload @>
                            '{"amount": 25000.00,
                              "recipient": {
                                  "accountId": "test-account"
                              }}'::JSONB
                            AND request_fingerprint =
                                'test-request-fingerprint'
                            AND idempotency_key =
                                'test-idempotency-key'
                            AND attempt_count = 2
                        FROM otp_challenge
                        WHERE id = :id
                        """)
                .param("id", challengeId)
                .query(Boolean.class)
                .single();

        assertThat(contextPreserved).isTrue();
    }

    @Test
    void permitsSyntheticChallengeToRecordFailedAttempt() {
        UUID challengeId = insertChallenge("FORGOT_PASSWORD");

        assertThat(updateChallenge(
                challengeId,
                """
                attempt_count = 1,
                updated_at = created_at + INTERVAL '1 minute'
                """
        )).isEqualTo(1);

        Boolean syntheticChallengePreserved = jdbcClient.sql("""
                        SELECT user_account_id IS NULL
                            AND target_email IS NULL
                            AND status = 'PENDING'
                            AND attempt_count = 1
                            AND verified_at IS NULL
                            AND consumed_at IS NULL
                        FROM otp_challenge
                        WHERE id = :id
                        """)
                .param("id", challengeId)
                .query(Boolean.class)
                .single();

        assertThat(syntheticChallengePreserved).isTrue();
    }

    // Test helpers

    private UUID insertChallenge(String purpose) {
        UUID id = UUID.randomUUID();

        UUID userAccountId =
                "LOGIN".equals(purpose)
                        ? createUserAccount()
                        : null;

        String targetEmail =
                "FORGOT_PASSWORD".equals(purpose)
                        ? null
                        : "otp-test@example.com";

        String contextPayload =
                "REGISTER_CUSTOMER".equals(purpose)
                        ? """
                          {
                              "passwordHash": "test-password-hash"
                          }
                          """
                        : null;

        jdbcClient.sql("""
                        INSERT INTO otp_challenge (
                            id,
                            challenge_reference,
                            user_account_id,
                            purpose,
                            target_email,
                            context_payload,
                            code_hash,
                            status,
                            expires_at,
                            attempt_count,
                            created_at,
                            updated_at,
                            last_code_issued_at
                        )
                        VALUES (
                            :id,
                            :challengeReference,
                            :userAccountId,
                            :purpose,
                            :targetEmail,
                            CAST(:contextPayload AS JSONB),
                            'test-otp-hash',
                            'PENDING',
                            TIMESTAMPTZ '2026-11-30 10:10:00+00',
                            0,
                            TIMESTAMPTZ '2026-11-30 10:00:00+00',
                            TIMESTAMPTZ '2026-11-30 10:00:00+00',
                            TIMESTAMPTZ '2026-11-30 10:00:00+00'
                        )
                        """)
                .param("id", id)
                .param("challengeReference", UUID.randomUUID())
                .param("userAccountId", userAccountId, Types.OTHER)
                .param("purpose", purpose)
                .param("targetEmail", targetEmail, Types.VARCHAR)
                .param("contextPayload", contextPayload, Types.VARCHAR)
                .update();

        return id;
    }

    private UUID createUserAccount() {
        UUID id = UUID.randomUUID();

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
                            'test-password-hash',
                            'CUSTOMER',
                            'ACTIVE',
                            TIMESTAMPTZ '2026-11-30 10:00:00+00',
                            TIMESTAMPTZ '2026-11-30 10:00:00+00'
                        )
                        """)
                .param("id", id)
                .param("loginId", "otp-test-" + id)
                .update();

        return id;
    }

    private int updateChallenge(
            UUID challengeId,
            String assignments
    ) {
        return jdbcClient.sql(
                        "UPDATE otp_challenge SET "
                                + assignments
                                + " WHERE id = :id"
                )
                .param("id", challengeId)
                .update();
    }

    private void assertConstraintViolation(
            Runnable operation,
            String expectedSqlState
    ) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        DataIntegrityViolationException.class,
                        exception -> assertThat(
                                exception.getMostSpecificCause()
                        ).isInstanceOfSatisfying(
                                SQLException.class,
                                sqlException -> assertThat(
                                        sqlException.getSQLState()
                                ).isEqualTo(expectedSqlState)
                        )
                );
    }
}

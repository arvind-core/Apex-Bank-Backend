package com.apexbank.modules.auth.infrastructure.persistence;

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
class OtpChallengeIdentityConstraintsIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void rejectsDuplicateChallengeReference() {
        UUID userAccountId = createUserAccount();
        UUID challengeReference = UUID.randomUUID();

        insertChallenge(
                challengeReference,
                userAccountId,
                "LOGIN"
        );

        assertConstraintViolation(
                () -> insertChallenge(
                        challengeReference,
                        userAccountId,
                        "LOGIN"
                ),
                "23505"
        );
    }

    @Test
    void rejectsNonexistentUserAccountReference() {
        assertConstraintViolation(
                () -> insertChallenge(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "LOGIN"
                ),
                "23503"
        );
    }

    @Test
    void rejectsLoginChallengeWithoutUserAccount() {
        assertConstraintViolation(
                () -> insertChallenge(
                        UUID.randomUUID(),
                        null,
                        "LOGIN"
                ),
                "23514"
        );
    }

    @Test
    void rejectsRegistrationChallengeWithExistingUserAccount() {
        UUID userAccountId = createUserAccount();

        assertConstraintViolation(
                () -> insertChallenge(
                        UUID.randomUUID(),
                        userAccountId,
                        "REGISTER_CUSTOMER"
                ),
                "23514"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "REGISTER_CUSTOMER",
            "FORGOT_USER_ID",
            "FORGOT_PASSWORD"
    })
    void permitsOwnerlessPublicChallenge(String purpose) {
        int insertedRows = insertChallenge(
                UUID.randomUUID(),
                null,
                purpose
        );

        assertThat(insertedRows).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "LOGIN",
            "FORGOT_USER_ID",
            "FORGOT_PASSWORD"
    })
    void permitsChallengeWithExistingUserAccount(String purpose) {
        UUID userAccountId = createUserAccount();

        int insertedRows = insertChallenge(
                UUID.randomUUID(),
                userAccountId,
                purpose
        );

        assertThat(insertedRows).isEqualTo(1);
    }

    private UUID createUserAccount() {
        UUID userAccountId = UUID.randomUUID();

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
                .param("id", userAccountId)
                .param("loginId", "otp-test-" + userAccountId)
                .update();

        return userAccountId;
    }

    private int insertChallenge(
            UUID challengeReference,
            UUID userAccountId,
            String purpose
    ) {
        String targetEmail =
                userAccountId == null
                        && "FORGOT_PASSWORD".equals(purpose)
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

        return jdbcClient.sql("""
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
                            updated_at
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
                            TIMESTAMPTZ '2026-11-30 10:00:00+00'
                        )
                        """)
                .param("id", UUID.randomUUID())
                .param("challengeReference", challengeReference)
                .param("userAccountId", userAccountId, Types.OTHER)
                .param("purpose", purpose)
                .param("targetEmail", targetEmail, Types.VARCHAR)
                .param("contextPayload", contextPayload, Types.VARCHAR)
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

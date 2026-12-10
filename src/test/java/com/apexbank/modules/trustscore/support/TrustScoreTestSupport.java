package com.apexbank.modules.trustscore.support;

import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public final class TrustScoreTestSupport {

    public static final Instant NOW =
            Instant.parse("2026-12-06T10:00:00Z");

    private TrustScoreTestSupport() {
    }

    public static void insertConfiguration(
            JdbcClient jdbc,
            Integer initialScore
    ) {

        jdbc.sql("""
                INSERT INTO bank_configuration (
                    id,
                    otp_length,
                    otp_validity_seconds,
                    otp_max_attempts,
                    otp_consumption_seconds,
                    otp_resend_cooldown_seconds,
                    initial_trust_score,
                    created_at,
                    updated_at
                ) VALUES (
                    1, 6, 300, 5, 120, 30,
                    :initialScore,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .param(
                        "initialScore",
                        initialScore,
                        Types.INTEGER
                )
                .update();
    }

    public static void insertLegacyOtpConfiguration(
            JdbcClient jdbc
    ) {

        jdbc.sql("""
                INSERT INTO bank_configuration (
                    id,
                    otp_length,
                    otp_validity_seconds,
                    otp_max_attempts,
                    otp_consumption_seconds,
                    otp_resend_cooldown_seconds,
                    created_at,
                    updated_at
                ) VALUES (
                    1, 6, 300, 5, 120, 30,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .update();
    }

    public static void updateInitialScore(
            JdbcClient jdbc,
            int initialScore
    ) {

        assertThat(jdbc.sql("""
                UPDATE bank_configuration
                SET initial_trust_score = :score,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = 1
                """)
                .param("score", initialScore)
                .update())
                .isEqualTo(1);
    }

    public static void insertAccount(
            JdbcClient jdbc,
            UUID accountId
    ) {

        jdbc.sql("""
                INSERT INTO user_account (
                    id,
                    login_id,
                    password_hash,
                    role,
                    status,
                    created_at,
                    updated_at
                ) VALUES (
                    :id,
                    :loginId,
                    'test-hash',
                    'CUSTOMER',
                    'ACTIVE',
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .param("id", accountId)
                .param("loginId", "test-" + accountId)
                .update();
    }

    public static UUID createCustomer(
            JdbcClient jdbc,
            CustomerIdentityProvisioner provisioner,
            UUID accountId,
            String phone
    ) {

        insertAccount(jdbc, accountId);

        return provisioner.provision(
                accountId,
                profile(
                        "trust-" + accountId + "@example.com",
                        phone
                ),
                false,
                false
        );
    }

    public static CustomerIdentityService.Profile profile(
            String email,
            String phone
    ) {

        return new CustomerIdentityService.Profile(
                "Trust Score Test Customer",
                LocalDate.of(2000, 1, 1),
                email,
                phone,
                new CustomerIdentityService.Address(
                        "Example Road",
                        null,
                        "Bengaluru",
                        "Karnataka",
                        "560001",
                        "IN"
                ),
                null
        );
    }

    public static UUID insertScore(
            JdbcClient jdbc,
            UUID customerId,
            int score
    ) {

        UUID scoreId = UUID.randomUUID();

        jdbc.sql("""
                INSERT INTO trust_score (
                    id,
                    customer_id,
                    current_score,
                    created_at,
                    updated_at
                ) VALUES (
                    :id,
                    :customerId,
                    :score,
                    :now,
                    :now
                )
                """)
                .param("id", scoreId)
                .param("customerId", customerId)
                .param("score", score)
                .param("now", Timestamp.from(NOW))
                .update();

        return scoreId;
    }

    public static UUID insertHistory(
            JdbcClient jdbc,
            UUID scoreId,
            Integer previousScore,
            Integer newScore,
            String reason,
            Instant createdAt
    ) {

        UUID historyId = UUID.randomUUID();

        jdbc.sql("""
                INSERT INTO trust_score_history (
                    id,
                    trust_score_id,
                    previous_score,
                    new_score,
                    reason,
                    created_at
                ) VALUES (
                    :id,
                    :scoreId,
                    :previousScore,
                    :newScore,
                    :reason,
                    :createdAt
                )
                """)
                .param("id", historyId)
                .param("scoreId", scoreId)
                .param(
                        "previousScore",
                        previousScore,
                        Types.INTEGER
                )
                .param("newScore", newScore, Types.INTEGER)
                .param("reason", reason, Types.VARCHAR)
                .param(
                        "createdAt",
                        Timestamp.from(createdAt)
                )
                .update();

        return historyId;
    }

    public static long scoreCount(
            JdbcClient jdbc,
            UUID customerId
    ) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM trust_score
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .query(Long.class)
                .single();
    }

    public static long historyCount(
            JdbcClient jdbc,
            UUID scoreId
    ) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM trust_score_history
                WHERE trust_score_id = :id
                """)
                .param("id", scoreId)
                .query(Long.class)
                .single();
    }

    public static int currentScore(
            JdbcClient jdbc,
            UUID customerId
    ) {

        return jdbc.sql("""
                SELECT current_score
                FROM trust_score
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .query(Integer.class)
                .single();
    }

    public static void assertSqlState(
            ThrowingCallable operation,
            String expectedSqlState
    ) {

        assertThatThrownBy(operation)
                .isInstanceOfSatisfying(
                        DataIntegrityViolationException.class,
                        exception -> assertSqlState(
                                exception,
                                expectedSqlState
                        )
                );
    }

    public static void assertSqlState(
            DataIntegrityViolationException exception,
            String expectedSqlState
    ) {

        Throwable cause = exception.getMostSpecificCause();

        assertThat(cause)
                .isInstanceOf(SQLException.class);

        assertThat(((SQLException) cause).getSQLState())
                .isEqualTo(expectedSqlState);
    }

    public static void cleanupCustomerGraph(
            JdbcClient jdbc,
            UUID accountId
    ) {

        jdbc.sql("""
                DELETE FROM trust_score_history
                WHERE trust_score_id IN (
                    SELECT ts.id
                    FROM trust_score ts
                    JOIN customer c
                        ON c.id = ts.customer_id
                    WHERE c.user_account_id = :accountId
                )
                """)
                .param("accountId", accountId)
                .update();

        jdbc.sql("""
                DELETE FROM trust_score
                WHERE customer_id IN (
                    SELECT id FROM customer
                    WHERE user_account_id = :accountId
                )
                """)
                .param("accountId", accountId)
                .update();

        jdbc.sql("""
                DELETE FROM customer_preferences
                WHERE customer_id IN (
                    SELECT id FROM customer
                    WHERE user_account_id = :accountId
                )
                """)
                .param("accountId", accountId)
                .update();

        jdbc.sql("""
                DELETE FROM customer
                WHERE user_account_id = :accountId
                """)
                .param("accountId", accountId)
                .update();

        jdbc.sql("""
                DELETE FROM user_account
                WHERE id = :accountId
                """)
                .param("accountId", accountId)
                .update();
    }

    public static void cleanupConfiguration(JdbcClient jdbc) {

        jdbc.sql("""
                DELETE FROM bank_configuration
                WHERE id = 1
                """)
                .update();
    }
}
package com.apexbank.modules.upi.support;

import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public final class UpiTestSupport {

    public static final String PHONE = "9876543210";

    public static final String ADDRESS = PHONE + "@upi-test";

    public static final String NOW = "2026-12-06T10:00:00Z";

    private UpiTestSupport() {
    }

    public static UUID createCustomer(
            JdbcClient jdbc,
            CustomerIdentityProvisioner provisioner,
            UUID accountId,
            String phone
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

        return provisioner.provision(
                accountId,
                new CustomerIdentityService.Profile(
                        "UPI Test Customer",
                        LocalDate.of(2000, 1, 1),
                        "upi-" + accountId + "@example.com",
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
                ),
                false,
                false
        );
    }

    public static void insertConfiguration(JdbcClient jdbc) {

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
                    1, 6, 300, 5, 120, 30, 50,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """).update();
    }

    public static void insertRaw(
            JdbcClient jdbc,
            UUID customerId,
            String address,
            String type,
            String status,
            UUID accountId,
            String createdAt,
            String updatedAt
    ) {

        jdbc.sql("""
                INSERT INTO upi (
                    id,
                    customer_id,
                    upi_address,
                    type,
                    status,
                    account_id,
                    created_at,
                    updated_at
                ) VALUES (
                    :id,
                    :customerId,
                    :address,
                    :type,
                    :status,
                    :accountId,
                    CAST(:createdAt AS TIMESTAMPTZ),
                    CAST(:updatedAt AS TIMESTAMPTZ)
                )
                """)
                .param("id", UUID.randomUUID())
                .param("customerId", customerId, Types.OTHER)
                .param("address", address, Types.VARCHAR)
                .param("type", type, Types.VARCHAR)
                .param("status", status, Types.VARCHAR)
                .param("accountId", accountId, Types.OTHER)
                .param("createdAt", createdAt, Types.VARCHAR)
                .param("updatedAt", updatedAt, Types.VARCHAR)
                .update();
    }

    public static void insertReserved(
            JdbcClient jdbc,
            UUID customerId,
            String address
    ) {

        insertRaw(
                jdbc,
                customerId,
                address,
                "DEFAULT_PHONE",
                "RESERVED",
                null,
                NOW,
                NOW
        );
    }

    public static long upiCount(
            JdbcClient jdbc,
            UUID customerId
    ) {

        return jdbc.sql("""
                SELECT COUNT(*)
                FROM upi
                WHERE customer_id = :id
                """)
                .param("id", customerId)
                .query(Long.class)
                .single();
    }

    public static void assertSqlState(
            ThrowingCallable operation,
            String expectedState
    ) {

        assertThatThrownBy(operation)
                .isInstanceOfSatisfying(
                        DataIntegrityViolationException.class,
                        failure -> {

                            Throwable cause =
                                    failure.getMostSpecificCause();

                            assertThat(cause)
                                    .isInstanceOf(SQLException.class);

                            assertThat(((SQLException) cause)
                                    .getSQLState())
                                    .isEqualTo(expectedState);
                        }
                );
    }

    public static void cleanupCustomer(
            JdbcClient jdbc,
            UUID accountId
    ) {

        jdbc.sql("""
                DELETE FROM upi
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
}
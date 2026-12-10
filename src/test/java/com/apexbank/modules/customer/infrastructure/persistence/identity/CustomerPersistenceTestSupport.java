package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

final class CustomerPersistenceTestSupport {

    static final Instant NOW =
            Instant.parse("2026-12-06T10:00:00Z");

    private CustomerPersistenceTestSupport() {
    }

    static UUID insertAccount(JdbcClient jdbc, String role) {
        UUID id = UUID.randomUUID();
        insertAccount(jdbc, id, role);
        return id;
    }

    static void insertAccount(
            JdbcClient jdbc,
            UUID id,
            String role
    ) {
        jdbc.sql("""
                INSERT INTO user_account (
                    id, login_id, password_hash,
                    role, status, created_at, updated_at
                ) VALUES (
                    :id, :loginId, 'test-hash',
                    :role, 'ACTIVE', :now, :now
                )
                """)
                .param("id", id)
                .param("loginId", "test-" + id)
                .param("role", role)
                .param("now", Timestamp.from(NOW))
                .update();
    }

    static UUID insertCustomer(
            JdbcClient jdbc,
            UUID accountId,
            String email,
            String phoneNumber,
            Long telegramChatId
    ) {
        UUID id = UUID.randomUUID();

        insertCustomer(
                jdbc, id, accountId,
                email, phoneNumber, telegramChatId
        );

        return id;
    }

    static void insertCustomer(
            JdbcClient jdbc,
            UUID id,
            UUID accountId,
            String email,
            String phoneNumber,
            Long telegramChatId
    ) {
        jdbc.sql("""
                INSERT INTO customer (
                    id, user_account_id,
                    full_name, date_of_birth,
                    email, phone_number,
                    address_line1, city, state,
                    postal_code, country,
                    telegram_chat_id,
                    created_at, updated_at
                ) VALUES (
                    :id, :accountId,
                    'Test Customer', DATE '2000-01-01',
                    :email, :phoneNumber,
                    'Example Road', 'Bengaluru', 'Karnataka',
                    '560001', 'IN',
                    :telegramChatId,
                    :now, :now
                )
                """)
                .param("id", id)
                .param("accountId", accountId, Types.OTHER)
                .param("email", email, Types.VARCHAR)
                .param("phoneNumber", phoneNumber, Types.VARCHAR)
                .param(
                        "telegramChatId",
                        telegramChatId,
                        Types.BIGINT
                )
                .param("now", Timestamp.from(NOW))
                .update();
    }

    static void insertPreferences(
            JdbcClient jdbc,
            UUID customerId,
            boolean marketingEnabled,
            boolean telegramEnabled
    ) {
        jdbc.sql("""
                INSERT INTO customer_preferences (
                    customer_id,
                    marketing_email_enabled,
                    non_critical_telegram_enabled,
                    created_at, updated_at
                ) VALUES (
                    :customerId,
                    :marketingEnabled,
                    :telegramEnabled,
                    :now, :now
                )
                """)
                .param("customerId", customerId)
                .param("marketingEnabled", marketingEnabled)
                .param("telegramEnabled", telegramEnabled)
                .param("now", Timestamp.from(NOW))
                .update();
    }

    static CustomerIdentityService.Profile profile(
            String email,
            String phoneNumber
    ) {
        return new CustomerIdentityService.Profile(
                "Test Customer",
                LocalDate.of(2000, 1, 1),
                email,
                phoneNumber,
                new CustomerIdentityService.Address(
                        "Example Road",
                        null,
                        "Bengaluru",
                        "Karnataka",
                        "560001",
                        "IN"
                ),
                "Test"
        );
    }
}
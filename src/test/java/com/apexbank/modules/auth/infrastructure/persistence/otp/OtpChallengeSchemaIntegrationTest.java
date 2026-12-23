package com.apexbank.modules.auth.infrastructure.persistence.otp;

import com.apexbank.TestcontainersConfiguration;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
class OtpChallengeSchemaIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void flywayV4CreatesOtpChallengeTable() {
        Boolean migrationApplied = jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM flyway_schema_history
                            WHERE version = '4'
                              AND script = 'V4__create_otp_challenge.sql'
                              AND success = true
                        )
                        """)
                .query(Boolean.class)
                .single();

        assertThat(migrationApplied)
                .as("Flyway V4 migration must be applied")
                .isTrue();
    }

    @Test
    void otpChallengeTableContainsExpectedColumnTypes() {
        Map<String, String> columnTypes = jdbcClient.sql("""
                    SELECT column_name, udt_name
                    FROM information_schema.columns
                    WHERE table_schema = 'public'
                      AND table_name = 'otp_challenge'
                    """)
                .query((rs, rowNum) -> Map.entry(
                        rs.getString("column_name"),
                        rs.getString("udt_name")
                ))
                .list()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue
                ));

        assertThat(columnTypes)
                .containsEntry("id", "uuid")
                .containsEntry("challenge_reference", "uuid")
                .containsEntry("user_account_id", "uuid")
                .containsEntry("purpose", "varchar")
                .containsEntry("target_email", "varchar")
                .containsEntry("context_payload", "jsonb")
                .containsEntry("code_hash", "text")
                .containsEntry("code_length", "int4")
                .containsEntry("recovery_suppressed", "bool")
                .containsEntry("status", "varchar")
                .containsEntry("verified_at", "timestamptz")
                .containsEntry("consumed_at", "timestamptz")
                .containsEntry("expires_at", "timestamptz")
                .containsEntry("attempt_count", "int4")
                .containsEntry("request_fingerprint", "text")
                .containsEntry("idempotency_key", "text")
                .containsEntry("created_at", "timestamptz")
                .containsEntry("updated_at", "timestamptz")
                .containsEntry("last_code_issued_at", "timestamptz")
                .doesNotContainKey("max_attempts")
                .hasSize(19);
    }

    @Test
    void otpChallengeTableContainsUserPurposeLookupIndex() {
        Boolean lookupIndexExists = jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_indexes
                            WHERE schemaname = 'public'
                              AND tablename = 'otp_challenge'
                              AND indexdef LIKE
                                  '%(user_account_id, purpose, created_at)%'
                        )
                        """)
                .query(Boolean.class)
                .single();

        assertThat(lookupIndexExists)
                .as("OTP user-purpose lookup index must exist")
                .isTrue();
    }

    @Test
    void otpChallengeTableContainsExpiryCleanupIndex() {
        Boolean expiryIndexExists = jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_indexes
                            WHERE schemaname = 'public'
                              AND tablename = 'otp_challenge'
                              AND indexdef LIKE '%(expires_at)%'
                        )
                        """)
                .query(Boolean.class)
                .single();

        assertThat(expiryIndexExists)
                .as("OTP expiry cleanup index must exist")
                .isTrue();
    }
}

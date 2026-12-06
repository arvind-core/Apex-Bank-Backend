package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class OtpPolicyPersistenceIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private BankConfigurationService configurationService;

    @Autowired
    private EntityManager entityManager;

    private OtpPolicyResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new OtpPolicyResolver(configurationService);
    }

    @Test
    void flywayV6MigrationIsApplied() {

        Boolean applied = jdbcClient.sql("""
                SELECT EXISTS (
                    SELECT 1
                    FROM flyway_schema_history
                    WHERE version = '6'
                      AND script =
                          'V6__create_bank_configuration.sql'
                      AND success = true
                )
                """)
                .query(Boolean.class)
                .single();

        assertThat(applied).isTrue();
    }

    @Test
    void missingConfigurationFailsSafely() {

        assertThatThrownBy(resolver::resolve)
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("OTP_POLICY_UNAVAILABLE");
                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE);
                        }
                );
    }

    @Test
    void readsPersistedPolicy() {

        insertConfiguration(1, 6, 300, 5, 120, 30);

        OtpPolicy policy = resolver.resolve();

        assertThat(policy.length()).isEqualTo(6);
        assertThat(policy.validityDuration())
                .isEqualTo(Duration.ofMinutes(5));
        assertThat(policy.maxAttempts()).isEqualTo(5);
        assertThat(policy.consumptionDuration())
                .isEqualTo(Duration.ofMinutes(2));
        assertThat(policy.resendCooldown())
                .isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void readsUpdatedPolicy() {

        insertConfiguration(1, 6, 300, 5, 120, 30);

        assertThat(resolver.resolve().maxAttempts())
                .isEqualTo(5);

        jdbcClient.sql("""
                UPDATE bank_configuration
                SET otp_max_attempts = 3,
                    updated_at = CURRENT_TIMESTAMP
                WHERE id = 1
                """)
                .update();

        entityManager.clear();

        assertThat(resolver.resolve().maxAttempts())
                .isEqualTo(3);
    }

    @Test
    void rejectsDuplicateSingletonConfiguration() {

        insertConfiguration(1, 6, 300, 5, 120, 30);

        assertThatThrownBy(() ->
                insertConfiguration(1, 6, 300, 5, 120, 30))
                .isInstanceOf(
                        DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @CsvSource({
            "2, 6, 300, 5, 120, 30",
            "1, 3, 300, 5, 120, 30",
            "1, 9, 300, 5, 120, 30",
            "1, 6, 29, 5, 120, 10",
            "1, 6, 901, 5, 120, 30",
            "1, 6, 300, 0, 120, 30",
            "1, 6, 300, 11, 120, 30",
            "1, 6, 300, 5, 29, 30",
            "1, 6, 300, 5, 601, 30",
            "1, 6, 300, 5, 120, 0",
            "1, 6, 300, 5, 120, -1",
            "1, 6, 300, 5, 120, 300",
            "1, 6, 300, 5, 120, 301"
    })
    void rejectsInvalidDatabaseConfiguration(
            int id,
            int length,
            int validity,
            int attempts,
            int consumption,
            int cooldown
    ) {

        assertThatThrownBy(() -> insertConfiguration(
                id,
                length,
                validity,
                attempts,
                consumption,
                cooldown
        )).isInstanceOf(DataIntegrityViolationException.class);
    }

    private void insertConfiguration(
            int id,
            int length,
            int validity,
            int attempts,
            int consumption,
            int cooldown
    ) {

        jdbcClient.sql("""
                INSERT INTO bank_configuration (
                    id,
                    otp_length,
                    otp_validity_seconds,
                    otp_max_attempts,
                    otp_consumption_seconds,
                    otp_resend_cooldown_seconds,
                    created_at,
                    updated_at
                )
                VALUES (
                    :id,
                    :length,
                    :validity,
                    :attempts,
                    :consumption,
                    :cooldown,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .param("id", id)
                .param("length", length)
                .param("validity", validity)
                .param("attempts", attempts)
                .param("consumption", consumption)
                .param("cooldown", cooldown)
                .update();
    }
}

package com.apexbank.modules.auth.application.otp;

import static com.apexbank.modules.configuration.support.BankConfigurationOtpTestSupport.insertConfiguration;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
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

        insertConfiguration(jdbcClient, 1, 6, 300, 5, 120, 30);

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

        insertConfiguration(jdbcClient, 1, 6, 300, 5, 120, 30);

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

}

package com.apexbank.modules.auth.application.otp;

import static com.apexbank.modules.configuration.support.BankConfigurationOtpTestSupport.insertConfiguration;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.BankPolicyValues.CustomerOtpPolicy;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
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
import java.time.Instant;
import java.util.UUID;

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

    @Autowired
    private ManageDebitCardConfiguration updates;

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
    void customerUpdateChangesTheResolvedLoginPolicyWhileEmployeePolicyStaysIsolated() {
        insertConfiguration(jdbcClient, 1, 6, 300, 5, 120, 30);
        var now = Instant.now();
        var admin = UserAccount.create("fixture-admin", "fixture-hash", UserRole.ADMIN, now);
        entityManager.persist(admin);
        entityManager.persist(Employee.create(admin, "fixture-admin", "Fixture Admin", "admin@example.test", now));
        entityManager.flush();
        var identity = new AdminIdentity(admin.getId());
        var employee = new EmployeeLoginOtpProperties(true, 8, Duration.ofSeconds(180), 3,
                Duration.ofSeconds(60), Duration.ofSeconds(60));
        var login = new LoginOtpPolicyResolver(resolver, employee);
        var before = login.resolve(UserRole.ADMIN);
        assertThat(login.resolve(UserRole.CUSTOMER).maxAttempts()).isEqualTo(5);

        long version = jdbcClient.sql("SELECT configuration_version FROM bank_configuration").query(Long.class).single();
        updates.update(identity, "customerOtpPolicy", new CustomerOtpPolicy(7, 150, 4, 70, 20),
                version, "Update fixture customer policy", UUID.randomUUID().toString());
        entityManager.flush();
        entityManager.clear();

        assertThat(login.resolve(UserRole.CUSTOMER))
                .isEqualTo(new OtpPolicy(7, Duration.ofSeconds(150), 4, Duration.ofSeconds(70), Duration.ofSeconds(20)));
        assertThat(login.resolve(UserRole.ADMIN)).isEqualTo(before);
        assertThat(login.resolve(UserRole.MANAGER)).isEqualTo(before);
    }

    private record AdminIdentity(UUID userId) implements AuthenticatedIdentity {
        @Override
        public String getName() {
            return userId.toString();
        }

        @Override
        public String role() {
            return "ADMIN";
        }
    }
}

package com.apexbank.modules.auth.infrastructure.bootstrap;

import com.apexbank.ApexBankBackendApplication;
import com.apexbank.modules.auth.application.bootstrap.FirstAdminProvisioningService;
import com.apexbank.modules.auth.application.token.TokenOperations;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationListener;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class FirstAdminBootstrapCliIntegrationTest {

    private static final String BOOTSTRAP_FLAG =
            "--bootstrap-first-admin";

    private static final String RAW_PASSWORD =
            "Integration-Test-Secret!2026";

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:17-alpine")
            );

    @Test
    void bootstrapsThroughNonWebContextAndRejectsSecondInvocation(
            CapturedOutput output
    ) {
        AtomicReference<ConfigurableApplicationContext> firstContext =
                new AtomicReference<>();

        SpringApplication firstApplication =
                createApplication(firstContext);

        int firstExitCode = FirstAdminBootstrapCli.run(
                new String[]{BOOTSTRAP_FLAG},
                validEnvironment(),
                firstApplication
        );

        assertThat(firstExitCode).isZero();

        assertThat(firstContext.get()).isNotNull();
        assertThat(firstContext.get().isActive()).isFalse();

        JdbcClient jdbcClient = createJdbcClient();

        assertThat(countAdmins(jdbcClient)).isEqualTo(1L);
        assertThat(countEmployees(jdbcClient)).isEqualTo(1L);
        assertThat(countBootstrapAudits(jdbcClient)).isEqualTo(1L);

        String passwordHash = jdbcClient.sql("""
                        SELECT password_hash
                        FROM user_account
                        WHERE login_id = 'admin.bootstrap'
                        """)
                .query(String.class)
                .single();

        assertThat(passwordHash)
                .startsWith("$argon2id$")
                .isNotEqualTo(RAW_PASSWORD);

        AtomicReference<ConfigurableApplicationContext> secondContext =
                new AtomicReference<>();

        int secondExitCode = FirstAdminBootstrapCli.run(
                new String[]{BOOTSTRAP_FLAG},
                validEnvironment(),
                createApplication(secondContext)
        );

        assertThat(secondExitCode).isEqualTo(1);

        assertThat(secondContext.get()).isNotNull();
        assertThat(secondContext.get().isActive()).isFalse();

        assertThat(countAdmins(jdbcClient)).isEqualTo(1L);
        assertThat(countEmployees(jdbcClient)).isEqualTo(1L);
        assertThat(countBootstrapAudits(jdbcClient)).isEqualTo(1L);

        assertThat(output.getAll())
                .doesNotContain(RAW_PASSWORD, passwordHash);
    }

    private SpringApplication createApplication(
            AtomicReference<ConfigurableApplicationContext> contextReference
    ) {
        SpringApplication application =
                new SpringApplication(
                        ApexBankBackendApplication.class
                );

        application.setAdditionalProfiles("test");

        application.setDefaultProperties(Map.of(
                "spring.datasource.url",
                POSTGRES.getJdbcUrl(),

                "spring.datasource.username",
                POSTGRES.getUsername(),

                "spring.datasource.password",
                POSTGRES.getPassword(),

                "spring.main.web-application-type",
                "servlet",

                "server.port",
                "0"
        ));

        application.addListeners(
                (ApplicationListener<ApplicationReadyEvent>) event -> {
                    ConfigurableApplicationContext context = event.getApplicationContext();

                    contextReference.set(context);

                    assertThat(context)
                            .isNotInstanceOf(WebApplicationContext.class);

                    assertThat(context.getBeansOfType(
                            SecurityFilterChain.class
                    )).isEmpty();

                    assertThat(context.getBeansOfType(
                            TokenOperations.class
                    )).isEmpty();

                    assertThat(context.getBeansOfType(
                            JwtDecoder.class
                    )).isEmpty();

                    assertThat(context.getBeansOfType(
                            JwtAuthenticationConverter.class
                    )).isEmpty();

                    assertThat(context.getBeansOfType(
                            FirstAdminProvisioningService.class
                    )).hasSize(1);

                    assertThat(context.getBeansOfType(
                            PasswordEncoder.class
                    )).hasSize(1);
                }
        );

        return application;
    }

    private JdbcClient createJdbcClient() {
        DriverManagerDataSource dataSource =
                new DriverManagerDataSource(
                        POSTGRES.getJdbcUrl(),
                        POSTGRES.getUsername(),
                        POSTGRES.getPassword()
                );

        return JdbcClient.create(dataSource);
    }

    private Long countAdmins(JdbcClient jdbcClient) {
        return jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM user_account
                        WHERE role = 'ADMIN'
                        """)
                .query(Long.class)
                .single();
    }

    private Long countEmployees(JdbcClient jdbcClient) {
        return jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM employee
                        """)
                .query(Long.class)
                .single();
    }

    private Long countBootstrapAudits(JdbcClient jdbcClient) {
        return jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM audit_log
                        WHERE action = 'FIRST_ADMIN_BOOTSTRAPPED'
                        """)
                .query(Long.class)
                .single();
    }

    private static Map<String, String> validEnvironment() {
        return Map.of(
                "APEXBANK_BOOTSTRAP_LOGIN_ID",
                "admin.bootstrap",

                "APEXBANK_BOOTSTRAP_PASSWORD",
                RAW_PASSWORD,

                "APEXBANK_BOOTSTRAP_FULL_NAME",
                "First Administrator",

                "APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER",
                "EMP-0001",

                "APEXBANK_BOOTSTRAP_EMAIL",
                "admin@apexbank.com"
        );
    }
}
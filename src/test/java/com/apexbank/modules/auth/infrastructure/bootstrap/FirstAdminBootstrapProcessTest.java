package com.apexbank.modules.auth.infrastructure.bootstrap;

import com.apexbank.ApexBankBackendApplication;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
class FirstAdminBootstrapProcessTest {

    private static final String BOOTSTRAP_FLAG =
            "--bootstrap-first-admin";

    private static final String RAW_PASSWORD =
            "Process-Test-Secret!2026";

    private static final Pattern TOMCAT_PORT_PATTERN =
            Pattern.compile("Tomcat started on port (\\d+)");

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:17-alpine")
            );

    @TempDir
    Path logDirectory;

    private int unavailableRedisPort;

    @Test
    void verifiesActualApplicationBootstrapLifecycle() throws Exception {
        try (SocketChannel unavailableRedis = SocketChannel.open()) {
            unavailableRedis.bind(
                    new InetSocketAddress("127.0.0.1", 0)
            );

            unavailableRedisPort =
                    ((InetSocketAddress) unavailableRedis
                            .getLocalAddress()).getPort();

            verifyBootstrapLifecycle();
        }
    }

    private void verifyBootstrapLifecycle() throws Exception {
        JdbcClient jdbcClient = createJdbcClient();

        verifyNormalStartup(jdbcClient);

        ProcessResult missingPassword = runCli(
                false,
                BOOTSTRAP_FLAG
        );

        assertThat(missingPassword.exitCode()).isEqualTo(2);
        assertNoSecretLeakage(missingPassword.output());
        assertNoBootstrapRecords(jdbcClient);

        ProcessResult additionalArguments = runCli(
                true,
                BOOTSTRAP_FLAG,
                "--password=" + RAW_PASSWORD
        );

        assertThat(additionalArguments.exitCode()).isEqualTo(2);
        assertNoSecretLeakage(additionalArguments.output());
        assertNoBootstrapRecords(jdbcClient);

        ProcessResult persistenceFailure =
                verifyPersistenceFailure(jdbcClient);

        ProcessResult successfulBootstrap = runCli(
                true,
                BOOTSTRAP_FLAG
        );

        assertThat(successfulBootstrap.exitCode()).isZero();

        assertThat(successfulBootstrap.output()).contains(
                "First Admin bootstrap completed successfully."
        );

        assertThat(successfulBootstrap.output())
                .doesNotContain(
                        "JWT_AUTHENTICATION_ENABLED",
                        "invalid-bootstrap-access-key",
                        "invalid-bootstrap-refresh-key",
                        "JWT signing key must"
                );

        assertNoSecretLeakage(successfulBootstrap.output());

        assertThat(countAdmins(jdbcClient)).isEqualTo(1L);
        assertThat(countEmployees(jdbcClient)).isEqualTo(1L);
        assertThat(countBootstrapAudits(jdbcClient)).isEqualTo(1L);

        ProcessResult repeatedBootstrap = runCli(
                true,
                BOOTSTRAP_FLAG
        );

        assertThat(repeatedBootstrap.exitCode()).isEqualTo(1);
        assertNoSecretLeakage(repeatedBootstrap.output());

        assertThat(countAdmins(jdbcClient)).isEqualTo(1L);
        assertThat(countEmployees(jdbcClient)).isEqualTo(1L);
        assertThat(countBootstrapAudits(jdbcClient)).isEqualTo(1L);

        assertNoSecretLeakage(persistenceFailure.output());
    }

    private void verifyNormalStartup(
            JdbcClient jdbcClient
    ) throws Exception {
        RunningProcess running = startProcess(true);

        try {
            int port = awaitWebStartup(running);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

            HttpResponse<String> healthResponse = client.send(
                    HttpRequest.newBuilder(
                                    URI.create(
                                            "http://localhost:" + port
                                                    + "/actuator/health"
                                    )
                            )
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );

            assertThat(healthResponse.statusCode()).isEqualTo(200);
            assertThat(healthResponse.body())
                    .contains("\"status\":\"UP\"");

            HttpResponse<String> metricsResponse = client.send(
                    HttpRequest.newBuilder(
                                    URI.create(
                                            "http://localhost:" + port
                                                    + "/actuator/metrics"
                                    )
                            )
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );

            assertThat(metricsResponse.statusCode()).isEqualTo(401);

            assertNoBootstrapRecords(jdbcClient);

        } finally {
            stopProcess(running.process());
        }

        assertNoBootstrapRecords(jdbcClient);

        assertNoSecretLeakage(
                Files.readString(running.logFile())
        );
    }

    private ProcessResult verifyPersistenceFailure(
            JdbcClient jdbcClient
    ) throws Exception {
        jdbcClient.sql("""
                        ALTER TABLE user_account
                        ADD CONSTRAINT test_reject_bootstrap_account
                        CHECK (login_id <> 'admin.bootstrap')
                        """)
                .update();

        try {
            ProcessResult result = runCli(
                    true,
                    BOOTSTRAP_FLAG
            );

            assertThat(result.exitCode()).isEqualTo(1);

            assertNoBootstrapRecords(jdbcClient);

            return result;

        } finally {
            jdbcClient.sql("""
                            ALTER TABLE user_account
                            DROP CONSTRAINT test_reject_bootstrap_account
                            """)
                    .update();
        }
    }

    private ProcessResult runCli(
            boolean includePassword,
            String... args
    ) throws Exception {
        RunningProcess running = startProcess(
                includePassword,
                args
        );

        try {
            assertThat(
                    running.process().waitFor(
                            90,
                            TimeUnit.SECONDS
                    )
            )
                    .as("Bootstrap process must terminate")
                    .isTrue();

            return new ProcessResult(
                    running.process().exitValue(),
                    Files.readString(running.logFile())
            );

        } finally {
            stopProcess(running.process());
        }
    }

    private RunningProcess startProcess(
            boolean includePassword,
            String... args
    ) throws Exception {
        List<String> command = new ArrayList<>();

        command.add(
                Path.of(
                        System.getProperty("java.home"),
                        "bin",
                        "java"
                ).toString()
        );

        String packagedJar =
                System.getProperty("apexbank.test.jar");

        if (packagedJar != null && !packagedJar.isBlank()) {
            Path jarPath = Path.of(packagedJar)
                    .toAbsolutePath();

            assertThat(jarPath).exists();

            command.add("-jar");
            command.add(jarPath.toString());

        } else {
            command.add("-cp");

            command.add(System.getProperty(
                    "surefire.test.class.path",
                    System.getProperty("java.class.path")
            ));

            command.add(
                    ApexBankBackendApplication.class.getName()
            );
        }

        command.addAll(List.of(args));

        ProcessBuilder builder = new ProcessBuilder(command);

        Map<String, String> environment =
                builder.environment();

        environment.clear();

        environment.putAll(Map.ofEntries(
                Map.entry(
                        "SPRING_PROFILES_ACTIVE",
                        "test"
                ),
                Map.entry(
                        "SPRING_DATASOURCE_URL",
                        POSTGRES.getJdbcUrl()
                ),
                Map.entry(
                        "SPRING_DATASOURCE_USERNAME",
                        POSTGRES.getUsername()
                ),
                Map.entry(
                        "SPRING_DATASOURCE_PASSWORD",
                        POSTGRES.getPassword()
                ),
                Map.entry(
                        "SPRING_MAIN_WEB_APPLICATION_TYPE",
                        "servlet"
                ),
                Map.entry(
                        "SERVER_PORT",
                        "0"
                ),
                Map.entry(
                        "APEXBANK_BOOTSTRAP_LOGIN_ID",
                        "admin.bootstrap"
                ),
                Map.entry(
                        "APEXBANK_BOOTSTRAP_FULL_NAME",
                        "First Administrator"
                ),
                Map.entry(
                        "APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER",
                        "EMP-0001"
                ),
                Map.entry(
                        "APEXBANK_BOOTSTRAP_EMAIL",
                        "admin@apexbank.com"
                ),
                Map.entry(
                        "SPRING_DATA_REDIS_HOST",
                        "127.0.0.1"
                ),Map.entry(
                        "SPRING_DATA_REDIS_PORT",
                        Integer.toString(unavailableRedisPort)
                ),
                Map.entry(
                        "SPRING_MAIL_HOST",
                        "127.0.0.1"
                ),
                Map.entry(
                        "SPRING_MAIL_PORT",
                        Integer.toString(unavailableRedisPort)
                )
        ));

        if (List.of(args).contains(BOOTSTRAP_FLAG)) {

            environment.put("JWT_ENABLED", "true");

            environment.put(
                    "JWT_ACCESS_SIGNING_KEY",
                    "invalid-bootstrap-access-key"
            );

            environment.put(
                    "JWT_REFRESH_SIGNING_KEY",
                    "invalid-bootstrap-refresh-key"
            );
        }

        if (includePassword) {
            environment.put(
                    "APEXBANK_BOOTSTRAP_PASSWORD",
                    RAW_PASSWORD
            );
        }

        Path logFile = Files.createTempFile(
                logDirectory,
                "apexbank-process-",
                ".log"
        );

        builder.redirectErrorStream(true);
        builder.redirectOutput(logFile.toFile());

        return new RunningProcess(
                builder.start(),
                logFile
        );
    }

    private int awaitWebStartup(
            RunningProcess running
    ) throws Exception {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(90);

        while (System.nanoTime() < deadline) {
            assertThat(running.process().isAlive())
                    .as("Normal application process must remain running")
                    .isTrue();

            String output =
                    Files.readString(running.logFile());

            var matcher =
                    TOMCAT_PORT_PATTERN.matcher(output);

            if (matcher.find()
                    && output.contains(
                    "Started ApexBankBackendApplication"
            )) {
                return Integer.parseInt(matcher.group(1));
            }

            Thread.sleep(100);
        }

        throw new AssertionError(
                "Normal web application did not start"
        );
    }

    private void stopProcess(Process process)
            throws InterruptedException {
        if (process.isAlive()) {
            process.destroy();

            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();

                assertThat(
                        process.waitFor(10, TimeUnit.SECONDS)
                ).isTrue();
            }
        }
    }

    private void assertNoSecretLeakage(String output) {
        assertThat(output.contains(RAW_PASSWORD))
                .as("Raw bootstrap password must not appear in output")
                .isFalse();

        assertThat(output.contains("$argon2id$"))
                .as("Password hash must not appear in output")
                .isFalse();
    }

    private void assertNoBootstrapRecords(
            JdbcClient jdbcClient
    ) {
        assertThat(countAdmins(jdbcClient)).isZero();
        assertThat(countEmployees(jdbcClient)).isZero();
        assertThat(countBootstrapAudits(jdbcClient)).isZero();
    }

    private JdbcClient createJdbcClient() {
        return JdbcClient.create(
                new DriverManagerDataSource(
                        POSTGRES.getJdbcUrl(),
                        POSTGRES.getUsername(),
                        POSTGRES.getPassword()
                )
        );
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

    private record RunningProcess(
            Process process,
            Path logFile
    ) {
    }

    private record ProcessResult(
            int exitCode,
            String output
    ) {
        @Override
        public String toString() {
            return "ProcessResult[exitCode=" + exitCode
                    + ", output=REDACTED]";
        }
    }
}
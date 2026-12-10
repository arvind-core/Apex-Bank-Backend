package com.apexbank.shared.logging;

import ch.qos.logback.classic.Level;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ch.qos.logback.classic.LoggerContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.TestConfiguration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

public class LoggingConfigurationTest {

    @TempDir
    Path temp;
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void localUsesConsoleAndPersistentSizeOnlyFiles() throws Exception {
        Path logs = temp.resolve("local-logs");
        String first = run("local", logs, "1MB", "first", 1);
        assertThat(first).contains("first-000", "APPLICATION_READY", "line-one__line-two", "first__second")
                .doesNotContain("probe-throwable-secret", "probe-sql-secret");
        Path active = logs.resolve("apex-bank.log");
        assertThat(active).exists();
        assertThat(Files.readString(active)).contains("first-000", "traceId=probe-trace");
        Files.setLastModifiedTime(active, FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
        String second = run("local", logs, "1MB", "second", 1);
        assertThat(second).contains("second-000");
        assertThat(Files.readString(active)).contains("first-000", "second-000");
        assertThat(names(logs)).containsExactly("apex-bank.log");
    }

    @Test
    void localRotatesBySizeAndRetainsAtMostFiveReadableGzipArchives() throws Exception {
        Path logs = temp.resolve("rolling");
        run("local", logs, "1KB", "rolling", 14);
        assertThat(names(logs)).containsExactlyInAnyOrder("apex-bank.log", "apex-bank.1.log.gz",
                "apex-bank.2.log.gz", "apex-bank.3.log.gz", "apex-bank.4.log.gz", "apex-bank.5.log.gz");
        StringBuilder retained = new StringBuilder(Files.readString(logs.resolve("apex-bank.log")));
        for (int i = 1; i <= 5; i++) {
            try (var gzip = new GZIPInputStream(Files.newInputStream(logs.resolve("apex-bank." + i + ".log.gz")))) {
                String contents = new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
                assertThat(contents).isNotBlank();
                retained.append(contents);
            }
        }
        assertThat(retained.toString()).contains("rolling-013").doesNotContain("rolling-000");
    }

    @Test
    void productionEmitsJsonOnlyWithoutFilesOrThrowableText() throws Exception {
        assertProduction("prod");
    }

    @Test
    void productionWinsOverLocal() throws Exception {
        assertProduction("local,prod");
    }

    @Test
    void testProfileWinsOverLocalAndProduction() throws Exception {
        Path logs = temp.resolve("test-logs");
        String output = run("local,prod,test", logs, "1KB", "test-mode", 2);
        assertThat(output).contains("test-mode-000", "[apex-bank-backend]", "traceId=probe-trace");
        assertThat(logs).doesNotExist();
        assertThat(output).doesNotContain("probe-throwable-secret");
    }

    @Test
    void testAndDefaultProfilesDoNotCreateFiles() throws Exception {
        Path testLogs = temp.resolve("test-only");
        assertThat(run("test", testLogs, "1KB", "test-only", 1)).contains("test-only-000");
        assertThat(testLogs).doesNotExist();
        Path defaultLogs = temp.resolve("default-only");
        assertThat(run("", defaultLogs, "1KB", "default-only", 1)).contains("default-only-000");
        assertThat(defaultLogs).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "test",
            "local",
            "prod"
    })
    void securityDiagnosticsAreFilteredByActualAppenders(
            String profile
    ) throws Exception {

        Path logs = temp.resolve("security-logs");

        String output = run(
                profile,
                logs,
                "1MB",
                "security",
                1
        );

        assertSecurityProbeOutput(output);

        if ("local".equals(profile)) {

            Path active = logs.resolve("apex-bank.log");

            assertThat(active).exists();

            assertSecurityProbeOutput(
                    Files.readString(active)
            );

        } else {

            assertThat(logs).doesNotExist();
        }
    }

    private static void assertSecurityProbeOutput(
            String output
    ) {

        assertThat(output)
                .contains(
                        "security-safe-application-control",
                        "security-safe-framework-warning"
                )
                .doesNotContain(
                        "security-oauth-diagnostic-secret",
                        "security-nimbus-diagnostic-secret",
                        "security-framework-debug-secret",
                        "security-framework-trace-secret",
                        "security-exception-secret"
                );
    }

    private void assertProduction(String profiles) throws Exception {
        Path logs = temp.resolve("prod-logs");
        String output = run(profiles, logs, "1KB", "production", 1);
        assertThat(logs).doesNotExist();
        assertThat(output).doesNotContain(":: Spring Boot ::", "probe-throwable-secret", "probe-sql-secret");
        List<JsonNode> entries = new ArrayList<>();
        for (String line : output.lines().filter(l -> !l.isBlank()).toList()) {
            entries.add(json.readTree(line));
        }
        var marker = entries.stream().filter(e -> "LOGGING_PROBE".equals(e.path("event").asText())).findFirst().orElseThrow();
        assertThat(marker.path("application").asText()).isEqualTo("apex-bank-backend");
        assertThat(marker.path("traceId").asText()).isEqualTo("probe-trace");
        assertThat(marker.path("level").asText()).isEqualTo("INFO");
        assertThat(marker.path("logger_name").asText()).isNotBlank();
        assertThat(java.time.OffsetDateTime.parse(marker.path("@timestamp").asText()).getOffset())
                .isEqualTo(java.time.ZoneOffset.UTC);
        assertThat(marker.path("durationMs").asLong()).isEqualTo(7L);
        assertThat(marker.path("operation").asText()).isEqualTo("PROBE");
        assertThat(marker.path("outcome").asText()).isEqualTo("SUCCEEDED");
        assertThat(entries).anySatisfy(e -> {
            assertThat(e.path("event").asText()).isEqualTo("LOGGING_PROBE_FAILURE");
            assertThat(e.has("stack_trace")).isFalse();
            assertThat(e.path("errorCode").asText()).isEqualTo("PROBE_FAILURE");
        });
    }

    private String run(String profiles, Path logDir, String threshold, String marker, int count) throws Exception {
        Path output = Files.createTempFile(temp, "probe-", ".txt");
        var command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.timezone=UTC", "-Dapex.probe.marker=" + marker, "-Dapex.probe.count=" + count,
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                Probe.class.getName(), "--spring.config.location=classpath:/application.yml"));
        if (!profiles.isEmpty()) command.add("--spring.profiles.active=" + profiles);
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().remove("SPRING_PROFILES_ACTIVE");
        builder.environment().remove("SPRING_PROFILES_INCLUDE");
        builder.environment().remove("SPRING_APPLICATION_JSON");
        builder.environment().put("APEXBANK_LOG_DIRECTORY", logDir.toString());
        builder.environment().put("APEXBANK_LOG_MAX_FILE_SIZE", threshold);
        var process = builder.start();
        try {
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).as("Logging probe timed out: %s", output).isTrue();
            String contents = Files.readString(output);
            assertThat(process.exitValue()).as("Logging probe output: %s", contents).isZero();
            return contents;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(10, TimeUnit.SECONDS);
            }
        }
    }

    private static List<String> names(Path dir) throws IOException {
        try (var paths = Files.list(dir)) {
            return paths.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    /** Minimal Boot process: loads actual application/profile logging, not the banking database. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Probe {
        public static void main(String[] args) {
            var application = new SpringApplication(Probe.class, ApplicationLifecycleLogging.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.setLogStartupInfo(false);
            application.setRegisterShutdownHook(false);
            try (var context = application.run(args)) {
                var logger = LoggerFactory.getLogger(Probe.class);
                String marker = System.getProperty("apex.probe.marker");
                int count = Integer.parseInt(System.getProperty("apex.probe.count"));
                MDC.put("traceId", "probe-trace");
                try {
                    for (int i = 0; i < count; i++) {
                        logger.atInfo().addKeyValue("event", "LOGGING_PROBE")
                                .addKeyValue("operation", "PROBE").addKeyValue("outcome", "SUCCEEDED")
                                .addKeyValue("durationMs", 7L)
                                .log("{}-{} {}", marker, String.format(java.util.Locale.ROOT, "%03d", i), "x".repeat(2048));
                    }
                    if (!marker.equals("rolling")) {
                        logger.atInfo().addKeyValue("event", "LOGGING_PROBE_CONTROL")
                                .addKeyValue("safeLabel", "first\r\nsecond").log("line-one\r\nline-two");
                        logger.atError().addKeyValue("event", "LOGGING_PROBE_FAILURE")
                                .addKeyValue("errorCode", "PROBE_FAILURE")
                                .setCause(new IllegalStateException("probe-throwable-secret")).log("Safe probe failure");
                        LoggerFactory.getLogger("org.hibernate.orm.jdbc.error").warn("ERROR: private value probe-sql-secret");

                        if (marker.equals("security")) {
                            emitSecurityDiagnostics();
                        }
                    }
                } finally {
                    MDC.remove("traceId");
                }
            } finally {
                ((LoggerContext) LoggerFactory.getILoggerFactory()).stop();
            }
        }
    }

    private static void emitSecurityDiagnostics() {

        LoggerContext context =
                (LoggerContext)
                        LoggerFactory.getILoggerFactory();

        var oauthLogger = context.getLogger(
                "org.springframework.security.oauth2.jwt.NimbusJwtDecoder"
        );

        var nimbusLogger = context.getLogger(
                "com.nimbusds.jwt.SignedJWT"
        );

        var frameworkLogger = context.getLogger(
                "org.springframework.security.web.FilterChainProxy"
        );

        // Deliberately override application.yml logger levels.
        // The appender filters must still reject unsafe events.
        oauthLogger.setLevel(Level.TRACE);
        nimbusLogger.setLevel(Level.TRACE);
        frameworkLogger.setLevel(Level.TRACE);

        for (Level level : new Level[]{
                Level.TRACE,
                Level.DEBUG,
                Level.INFO,
                Level.WARN,
                Level.ERROR
        }) {

            switch (level.toInt()) {

                case Level.TRACE_INT -> {
                    oauthLogger.trace(
                            "security-oauth-diagnostic-secret"
                    );
                    nimbusLogger.trace(
                            "security-nimbus-diagnostic-secret"
                    );
                }

                case Level.DEBUG_INT -> {
                    oauthLogger.debug(
                            "security-oauth-diagnostic-secret"
                    );
                    nimbusLogger.debug(
                            "security-nimbus-diagnostic-secret"
                    );
                }

                case Level.INFO_INT -> {
                    oauthLogger.info(
                            "security-oauth-diagnostic-secret"
                    );
                    nimbusLogger.info(
                            "security-nimbus-diagnostic-secret"
                    );
                }

                case Level.WARN_INT -> {
                    oauthLogger.warn(
                            "security-oauth-diagnostic-secret"
                    );
                    nimbusLogger.warn(
                            "security-nimbus-diagnostic-secret"
                    );
                }

                case Level.ERROR_INT -> {
                    oauthLogger.error(
                            "security-oauth-diagnostic-secret",
                            new IllegalStateException(
                                    "security-exception-secret"
                            )
                    );
                    nimbusLogger.error(
                            "security-nimbus-diagnostic-secret"
                    );
                }

                default -> throw new IllegalStateException(
                        "Unexpected logging level"
                );
            }
        }

        frameworkLogger.debug(
                "security-framework-debug-secret"
        );

        frameworkLogger.trace(
                "security-framework-trace-secret"
        );

        frameworkLogger.warn(
                "security-safe-framework-warning"
        );

        LoggerFactory.getLogger(Probe.class)
                .warn(
                        "security-safe-application-control"
                );
    }
}

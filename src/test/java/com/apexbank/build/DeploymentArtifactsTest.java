package com.apexbank.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class DeploymentArtifactsTest {
    private static final String HANDLER =
            "com/apexbank/modules/account/infrastructure/scheduling/ScheduledJobsHandler.class";
    private static final String REPAIR_HANDLER =
            "com/apexbank/modules/account/infrastructure/scheduling/WakeRepairHandler.class";
    private static final String WAKE_HANDLER =
            "com/apexbank/modules/account/infrastructure/scheduling/DemandWakeHandler.class";
    private static final String BRANCH_TRANSFER_EXECUTION =
            "com/apexbank/modules/account/application/branchtransfer/BranchTransferExecution.class";
    private static final String BRANCH_DECOMMISSION_EXECUTION =
            "com/apexbank/modules/organization/application/decommission/BranchDecommissionExecution.class";
    private static final String EMAIL_HANDLER =
            "com/apexbank/modules/notification/infrastructure/queue/EmailNotificationHandler.class";
    private static final String TELEGRAM_HANDLER =
            "com/apexbank/modules/notification/infrastructure/queue/TelegramNotificationHandler.class";
    private static final String EMAIL_PUSH_HANDLER =
            "com/apexbank/modules/notification/infrastructure/queue/EmailPushHandler.class";
    private static final String TELEGRAM_PUSH_HANDLER =
            "com/apexbank/modules/notification/infrastructure/queue/TelegramPushHandler.class";
    private static final String LOAN_COLLECTION = "com/apexbank/modules/loan/application/LoanCollection.class";
    private static final String STATEMENT_WORKER = "com/apexbank/modules/statement/application/StatementWorker.class";
    private static final String CLEANUP_WORKER =
            "com/apexbank/modules/auth/application/cleanup/ScheduledAuthenticationCleanup.class";
    private static final String CLEANUP_EVENT = "com/apexbank/shared/scheduling/AuthenticationCleanupRequested.class";
    private static final String REQUEST_CLEANUP_WORKER =
            "com/apexbank/modules/account/application/cleanup/ScheduledRequestCleanup.class";
    private static final String REQUEST_CLEANUP_EVENT = "com/apexbank/shared/scheduling/RequestCleanupRequested.class";
    private static final String MIGRATION = "V1__fixture.sql";
    private static final byte[] FIXTURE = {1, 2, 3};
    @TempDir private Path directory;

    @Test
    void producesAReproducibleFlatArchiveWithProductionResourcesAndRuntimeLibraries() throws Exception {
        var jar = writeHttpFixture(null);
        var first = directory.resolve("scheduled-jobs.zip");
        var second = directory.resolve("scheduled-jobs-rebuilt.zip");

        assertThat(run(jar, first)).isZero();
        assertThat(run(jar, second)).isZero();
        assertThat(Files.mismatch(first, second)).isEqualTo(-1);
        try (var zip = new ZipFile(first.toFile())) {
            assertThat(zip.stream().map(entry -> entry.getName()).toList())
                    .contains(HANDLER, STATEMENT_WORKER, CLEANUP_WORKER, CLEANUP_EVENT, REQUEST_CLEANUP_WORKER,
                            REQUEST_CLEANUP_EVENT, WAKE_HANDLER, REPAIR_HANDLER, EMAIL_HANDLER,
                            TELEGRAM_HANDLER, EMAIL_PUSH_HANDLER, TELEGRAM_PUSH_HANDLER, LOAN_COLLECTION, BRANCH_TRANSFER_EXECUTION, BRANCH_DECOMMISSION_EXECUTION,
                            "application.yml", "application-prod.yml",
                            "db/migration/" + MIGRATION, "lib/scheduler-fixture.jar", "lib/sqs-fixture.jar")
                    .noneMatch(name -> name.startsWith("BOOT-INF/"));
            try (var input = zip.getInputStream(zip.getEntry("lib/scheduler-fixture.jar"))) {
                assertThat(input.readAllBytes()).containsExactly(FIXTURE);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"BOOT-INF/classes/application-local.yml", "BOOT-INF/classes/application-local.yaml",
            "BOOT-INF/classes/application-local.properties", "BOOT-INF/classes/application-local.yml.example",
            "BOOT-INF/classes/application-test.yml", "BOOT-INF/classes/employee-security-test.properties",
            "application-local.yml", "BOOT-INF/classes/config/private.yml"})
    void rejectsDevelopmentAndPrivateResourcesEvenIfTheyReachTheBootJar(String forbidden) throws Exception {
        var jar = writeHttpFixture(forbidden);
        var zip = directory.resolve("scheduled-jobs.zip");

        assertThat(run(jar, zip)).isNotZero();
        assertThat(zip).doesNotExist();
    }

    @Test
    void rejectsAnArtifactWithAnOmittedMigration() throws Exception {
        var jar = writeHttpFixture(null);
        Files.createFile(directory.resolve("V2__missing.sql"));

        assertThat(run(jar, directory.resolve("scheduled-jobs.zip"))).isNotZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {CLEANUP_WORKER, REQUEST_CLEANUP_WORKER, REQUEST_CLEANUP_EVENT, WAKE_HANDLER, REPAIR_HANDLER, EMAIL_PUSH_HANDLER, TELEGRAM_PUSH_HANDLER, "lambda-fixture.jar", "sqs-fixture.jar"})
    void rejectsAnArtifactWithoutRequiredWorkerComponents(String omitted) throws Exception {
        var jar = writeHttpFixture(null, omitted);
        assertThat(run(jar, directory.resolve("scheduled-jobs.zip"))).isNotZero();
    }

    private int run(Path jar, Path zip) throws IOException, InterruptedException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                ".mvn/DeploymentArtifacts.java", jar.toString(), zip.toString(), directory.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    private Path writeHttpFixture(String forbidden) throws IOException {
        return writeHttpFixture(forbidden, null);
    }

    private Path writeHttpFixture(String forbidden, String omitted) throws IOException {
        Files.createFile(directory.resolve(MIGRATION));
        var manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "org.springframework.boot.loader.launch.JarLauncher");
        manifest.getMainAttributes().putValue("Start-Class", "com.apexbank.ApexBankBackendApplication");
        var jar = directory.resolve("http.jar");
        try (var output = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            for (String file : List.of(HANDLER, WAKE_HANDLER, REPAIR_HANDLER, STATEMENT_WORKER, CLEANUP_WORKER, CLEANUP_EVENT,
                    REQUEST_CLEANUP_WORKER, REQUEST_CLEANUP_EVENT, EMAIL_HANDLER, TELEGRAM_HANDLER,
                    EMAIL_PUSH_HANDLER, TELEGRAM_PUSH_HANDLER, LOAN_COLLECTION, BRANCH_TRANSFER_EXECUTION, BRANCH_DECOMMISSION_EXECUTION,
                    "com/apexbank/ApexBankBackendApplication.class",
                    "application.yml", "application-prod.yml", "logback-spring.xml", "db/migration/" + MIGRATION,
                    "redis/login-rate-limit.lua", "redis/otp-rate-limit.lua", "redis/refresh-token-state.lua",
                    "redis/debit-card-pin-attempts.lua")) {
                if (!file.equals(omitted)) {
                    write(output, "BOOT-INF/classes/" + file);
                }
            }
            for (String library : List.of("spring-boot", "scheduler", "lambda", "sqs", "sns", "aws-lambda-java-core", "postgresql",
                    "flyway-core", "flyway-database-postgresql")) {
                String file = library + "-fixture.jar";
                if (!file.equals(omitted)) {
                    write(output, "BOOT-INF/lib/" + file);
                }
            }
            if (forbidden != null) {
                write(output, forbidden);
            }
        }
        return jar;
    }

    private static void write(JarOutputStream output, String name) throws IOException {
        output.putNextEntry(new JarEntry(name));
        output.write(FIXTURE);
        output.closeEntry();
    }
}

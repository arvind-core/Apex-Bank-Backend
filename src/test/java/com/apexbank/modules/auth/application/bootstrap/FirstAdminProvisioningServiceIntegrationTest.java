package com.apexbank.modules.auth.application.bootstrap;

import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.system.CapturedOutput;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.identity.Employee;
import com.apexbank.modules.auth.domain.identity.EmployeeStatus;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserAccountStatus;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.EmployeeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import java.util.stream.Stream;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DataIntegrityViolationException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.assertj.core.api.Assertions.assertThat;

@Import({
        TestcontainersConfiguration.class,
        FirstAdminProvisioningService.class
})
@ActiveProfiles("test")
@SpringBootTest
class FirstAdminProvisioningServiceIntegrationTest {

    @Autowired
    private FirstAdminProvisioningService provisioningService;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private EmployeeRepository employeeRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private static final long FIRST_ADMIN_LOCK_KEY = 0x4150455841444D31L;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void provisionsActiveAdminWithAssociatedEmployeeAndHashedPassword() {
        String loginId = "admin.bootstrap";
        String rawPassword = "Test-Only-Password!2026";
        String fullName = "First Administrator";
        String employeeNumber = "EMP-0001";
        String email = "Admin@ApexBank.com";

        assertThat(userAccountRepository.existsByRole(UserRole.ADMIN))
                .isFalse();

        UUID adminId = provisioningService.provision(
                loginId,
                rawPassword,
                fullName,
                employeeNumber,
                email
        );

        assertThat(adminId).isNotNull();

        UserAccount account = userAccountRepository
                .findById(adminId)
                .orElseThrow();

        Employee employee = employeeRepository
                .findByUserAccountId(adminId)
                .orElseThrow();

        assertThat(account.getLoginId()).isEqualTo(loginId);
        assertThat(account.getRole()).isEqualTo(UserRole.ADMIN);
        assertThat(account.getStatus())
                .isEqualTo(UserAccountStatus.ACTIVE);
        assertThat(account.getLastLoginAt()).isNull();

        assertThat(account.getPasswordHash())
                .startsWith("$argon2id$")
                .isNotEqualTo(rawPassword);

        assertThat(passwordEncoder.matches(
                rawPassword,
                account.getPasswordHash()
        )).isTrue();

        assertThat(employee.getEmployeeNumber())
                .isEqualTo(employeeNumber);
        assertThat(employee.getFullName()).isEqualTo(fullName);
        assertThat(employee.getEmail())
                .isEqualTo("admin@apexbank.com");
        assertThat(employee.getStatus())
                .isEqualTo(EmployeeStatus.ACTIVE);

        assertThat(account.getCreatedAt()).isNotNull();
        assertThat(employee.getCreatedAt())
                .isEqualTo(account.getCreatedAt());

        assertThat(userAccountRepository.count()).isEqualTo(1);
        assertThat(employeeRepository.count()).isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(UserAccountStatus.class)
    void rejectsBootstrapWhenAdminAlreadyExists(
            UserAccountStatus status
    ) {
        Instant now = Instant.parse("2026-11-03T12:00:00Z");

        UserAccount existingAdmin = UserAccount.create(
                "admin.existing",
                passwordEncoder.encode("Existing-Admin-Password!2026"),
                UserRole.ADMIN,
                now
        );

        switch (status) {
            case ACTIVE -> {
                // Newly created accounts are already active.
            }
            case LOCKED -> existingAdmin.lock(now);
            case INACTIVE -> existingAdmin.deactivate(now);
        }

        userAccountRepository.saveAndFlush(existingAdmin);

        assertThatThrownBy(() -> provisioningService.provision(
                "admin.second",
                "Second-Admin-Password!2026",
                "Second Administrator",
                "EMP-0002",
                "second.admin@apexbank.com"
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("First Admin already exists");

        assertThat(userAccountRepository.count()).isEqualTo(1);
        assertThat(employeeRepository.count()).isZero();

        assertThat(userAccountRepository
                .findByLoginId("admin.second"))
                .isEmpty();

        assertThat(userAccountRepository
                .findById(existingAdmin.getId())
                .orElseThrow()
                .getStatus())
                .isEqualTo(status);
    }

    @ParameterizedTest
    @CsvSource({
            "' manager.existing ', EMP-0002, new@apexbank.com, Login ID already exists",
            "admin.bootstrap, ' EMP-0001 ', new@apexbank.com, Employee number already exists",
            "admin.bootstrap, EMP-0002, EXISTING@APEXBANK.COM, Employee email already exists"
    })
    void rejectsDuplicateIdentity(
            String loginId,
            String employeeNumber,
            String email,
            String expectedMessage
    ) {
        Instant now = Instant.parse("2026-11-03T12:00:00Z");

        UserAccount existingAccount = userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "manager.existing",
                        passwordEncoder.encode("Existing-Password!2026"),
                        UserRole.MANAGER,
                        now
                )
        );

        employeeRepository.saveAndFlush(
                Employee.create(
                        existingAccount,
                        "EMP-0001",
                        "Existing Manager",
                        "existing@apexbank.com",
                        now
                )
        );

        assertThatThrownBy(() -> provisioningService.provision(
                loginId,
                "Bootstrap-Password!2026",
                "First Administrator",
                employeeNumber,
                email
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(expectedMessage);

        assertThat(userAccountRepository.count()).isEqualTo(1);
        assertThat(employeeRepository.count()).isEqualTo(1);

        assertThat(userAccountRepository.existsByRole(UserRole.ADMIN))
                .isFalse();
    }

    @ParameterizedTest
    @MethodSource("invalidBootstrapInputs")
    void rejectsInvalidBootstrapInput(
            String field,
            String invalidValue
    ) {
        String loginId = "admin.bootstrap";
        String password = "Bootstrap-Password!2026";
        String fullName = "First Administrator";
        String employeeNumber = "EMP-0001";
        String email = "admin@apexbank.com";

        assertThatThrownBy(() -> provisioningService.provision(
                field.equals("loginId") ? invalidValue : loginId,
                field.equals("password") ? invalidValue : password,
                field.equals("fullName") ? invalidValue : fullName,
                field.equals("employeeNumber") ? invalidValue : employeeNumber,
                field.equals("email") ? invalidValue : email
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid bootstrap input: " + field);

        assertThat(userAccountRepository.count()).isZero();
        assertThat(employeeRepository.count()).isZero();
    }

    @Test
    void preservesOriginalPasswordCharacters() {
        String rawPassword = "  Bootstrap-Password!2026  ";

        UUID adminId = provisioningService.provision(
                "admin.bootstrap",
                rawPassword,
                "First Administrator",
                "EMP-0001",
                "admin@apexbank.com"
        );

        UserAccount account = userAccountRepository
                .findById(adminId)
                .orElseThrow();

        assertThat(passwordEncoder.matches(
                rawPassword,
                account.getPasswordHash()
        )).isTrue();

        assertThat(passwordEncoder.matches(
                rawPassword.trim(),
                account.getPasswordHash()
        )).isFalse();
    }

    @Test
    void acceptsPasswordAtDefensiveBoundaryWithoutApplyingCustomerCreationPolicy() {
        String rawPassword = " " + "😀".repeat(2047) + " ";
        assertThat(rawPassword.length()).isEqualTo(4096);
        UUID accountId = provisioningService.provision("admin.boundary", rawPassword,
                "First Administrator", "EMP-BOUNDARY", "boundary@example.com");
        assertThat(passwordEncoder.matches(rawPassword,
                userAccountRepository.findById(accountId).orElseThrow().getPasswordHash())).isTrue();
    }

    @Test
    void doesNotImposeCustomerMinimumPasswordLengthOnBootstrap() {
        UUID accountId = provisioningService.provision("admin.short", "x",
                "First Administrator", "EMP-SHORT", "short@example.com");
        assertThat(passwordEncoder.matches("x",
                userAccountRepository.findById(accountId).orElseThrow().getPasswordHash())).isTrue();
    }

    @Test
    void serializesConcurrentFirstAdminProvisioning() throws Exception {
        TransactionTemplate transactionTemplate =
                new TransactionTemplate(transactionManager);

        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        CountDownLatch firstAdminStaged = new CountDownLatch(1);

        ExecutorService executor = Executors.newSingleThreadExecutor();

        try {
            Future<UUID> secondAttempt = executor.submit(() -> {
                if (!firstAdminStaged.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(
                            "Test coordination timed out"
                    );
                }

                return provisioningService.provision(
                        "admin.second",
                        "Second-Admin-Password!2026",
                        "Second Administrator",
                        "EMP-0002",
                        "second.admin@apexbank.com"
                );
            });

            Boolean lockContentionObserved = transactionTemplate.execute(
                    status -> {
                        provisioningService.provision(
                                "admin.first",
                                "First-Admin-Password!2026",
                                "First Administrator",
                                "EMP-0001",
                                "first.admin@apexbank.com"
                        );

                        userAccountRepository.flush();

                        boolean firstTransactionHoldsLock =
                                hasBootstrapAdvisoryLock(true);

                        firstAdminStaged.countDown();

                        boolean secondTransactionWaitsForLock =
                                awaitBootstrapLockContention(secondAttempt);

                        return firstTransactionHoldsLock
                                && secondTransactionWaitsForLock;
                    }
            );

            // The first transaction has now committed.

            assertThatThrownBy(() ->
                    secondAttempt.get(15, TimeUnit.SECONDS)
            )
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("First Admin already exists");

            assertThat(lockContentionObserved)
                    .as("PostgreSQL must serialize bootstrap transactions")
                    .isTrue();

            assertThat(userAccountRepository.count()).isEqualTo(1);
            assertThat(employeeRepository.count()).isEqualTo(1);
            assertThat(countBootstrapAudits()).isEqualTo(1L);

            UserAccount firstAdmin = userAccountRepository
                    .findByLoginId("admin.first")
                    .orElseThrow();

            assertThat(firstAdmin.getRole()).isEqualTo(UserRole.ADMIN);
            assertThat(firstAdmin.getStatus())
                    .isEqualTo(UserAccountStatus.ACTIVE);

            assertThat(employeeRepository.findByUserAccountId(
                    firstAdmin.getId()
            )).isPresent();

            assertThat(userAccountRepository.findByLoginId("admin.second"))
                    .isEmpty();

            assertThat(employeeRepository.findByEmployeeNumber("EMP-0002"))
                    .isEmpty();

        } finally {
            executor.shutdownNow();

            assertThat(executor.awaitTermination(30, TimeUnit.SECONDS))
                    .isTrue();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void recordsExactlyOneSystemAuditEventForSuccessfulBootstrap(CapturedOutput output) {
        int logStart = output.getAll().length();
        UUID adminId = provisionTestAdmin();
        assertThat(output.getAll().substring(logStart))
                .contains("event=\"FIRST_ADMIN_BOOTSTRAPPED\"");

        Long matchingRecords = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM audit_log
                    WHERE action = 'FIRST_ADMIN_BOOTSTRAPPED'
                      AND entity_type = 'USER_ACCOUNT'
                      AND entity_id = :entityId
                      AND user_account_id IS NULL
                      AND actor_role IS NULL
                      AND branch_id IS NULL
                      AND old_state IS NULL
                      AND new_state = CAST(:newState AS JSONB)
                      AND reason IS NULL
                      AND created_at IS NOT NULL
                    """)
                .param("entityId", adminId.toString())
                .param("newState", "{\"status\":\"ACTIVE\"}")
                .query(Long.class)
                .single();

        assertThat(matchingRecords).isEqualTo(1L);
        assertThat(countBootstrapAudits()).isEqualTo(1L);

        assertThatThrownBy(() -> provisioningService.provision(
                "admin.second",
                "Second-Admin-Password!2026",
                "Second Administrator",
                "EMP-0002",
                "second.admin@apexbank.com"
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("First Admin already exists");

        assertThat(countBootstrapAudits()).isEqualTo(1L);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void rollsBackEntireBootstrapWhenAuditPersistenceFails(CapturedOutput output) {
        jdbcClient.sql("""
                    ALTER TABLE audit_log
                    ADD CONSTRAINT test_reject_bootstrap_audit
                    CHECK (action <> 'FIRST_ADMIN_BOOTSTRAPPED')
                    """)
                .update();

        try {
            int logStart = output.getAll().length();
            assertThatThrownBy(this::provisionTestAdmin)
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("test_reject_bootstrap_audit");

            assertBootstrapRolledBack();
            assertThat(output.getAll().substring(logStart))
                    .doesNotContain("event=\"FIRST_ADMIN_BOOTSTRAPPED\"");

        } finally {
            jdbcClient.sql("""
                        ALTER TABLE audit_log
                        DROP CONSTRAINT test_reject_bootstrap_audit
                        """)
                    .update();
        }

        UUID adminId = provisionTestAdmin();

        assertThat(adminId).isNotNull();
        assertThat(userAccountRepository.count()).isEqualTo(1);
        assertThat(employeeRepository.count()).isEqualTo(1);
        assertThat(countBootstrapAudits()).isEqualTo(1L);
    }

    @Test
    void rollsBackEntireBootstrapWhenEmployeePersistenceFails() {
        jdbcClient.sql("""
                    ALTER TABLE employee
                    ADD CONSTRAINT test_reject_bootstrap_employee
                    CHECK (employee_number <> 'EMP-ROLLBACK-TEST')
                    """)
                .update();

        try {
            assertThatThrownBy(() -> provisioningService.provision(
                    "admin.bootstrap",
                    "Bootstrap-Password!2026",
                    "First Administrator",
                    "EMP-ROLLBACK-TEST",
                    "admin@apexbank.com"
            ))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining(
                            "test_reject_bootstrap_employee"
                    );

            assertBootstrapRolledBack();

        } finally {
            jdbcClient.sql("""
                        ALTER TABLE employee
                        DROP CONSTRAINT test_reject_bootstrap_employee
                        """)
                    .update();
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void rollsBackAuditTogetherWithIdentityRecords(CapturedOutput output) {
        int logStart = output.getAll().length();
        TransactionTemplate transactionTemplate =
                new TransactionTemplate(transactionManager);

        transactionTemplate.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );

        Long stagedAuditCount = transactionTemplate.execute(status -> {
            UUID adminId = provisionTestAdmin();

            userAccountRepository.flush();

            assertThat(userAccountRepository.findById(adminId))
                    .isPresent();

            assertThat(employeeRepository.findByUserAccountId(adminId))
                    .isPresent();

            Long auditCount = countBootstrapAudits();

            status.setRollbackOnly();

            return auditCount;
        });

        assertBootstrapRolledBack();
        assertThat(output.getAll().substring(logStart))
                .doesNotContain("event=\"FIRST_ADMIN_BOOTSTRAPPED\"");

        assertThat(stagedAuditCount)
                .as("Audit must exist inside the provisioning transaction")
                .isEqualTo(1L);
    }

    @AfterEach
    void cleanUp() {
        jdbcClient.sql("""
                    DELETE FROM audit_log
                    WHERE action = 'FIRST_ADMIN_BOOTSTRAPPED'
                    """)
                .update();

        employeeRepository.deleteAllInBatch();
        userAccountRepository.deleteAllInBatch();
    }

    private static Stream<Arguments> invalidBootstrapInputs() {
        Stream<Arguments> missingInputs = Stream.of(
                "loginId",
                "password",
                "fullName",
                "employeeNumber",
                "email"
        ).flatMap(field ->
                Stream.<String>of(null, "", "   ")
                        .map(value -> Arguments.of(field, value))
        );

        Stream<Arguments> malformedInputs = Stream.of(
                Arguments.of("loginId", "a".repeat(65)),
                Arguments.of("password", "a".repeat(4097)),
                Arguments.of("password", "invalid-" + (char) 0xD800),
                Arguments.of("password", "invalid-" + (char) 0xDC00),
                Arguments.of("fullName", "a".repeat(151)),
                Arguments.of("employeeNumber", "a".repeat(33)),
                Arguments.of(
                        "email",
                        "a".repeat(243) + "@example.com"
                ),
                Arguments.of("email", "invalid-email")
        );

        return Stream.concat(missingInputs, malformedInputs);
    }

    private boolean hasBootstrapAdvisoryLock(boolean granted) {
        return jdbcClient.sql("""
                    SELECT EXISTS (
                        SELECT 1
                        FROM pg_locks
                        WHERE locktype = 'advisory'
                          AND mode = 'ExclusiveLock'
                          AND database = (
                              SELECT oid
                              FROM pg_database
                              WHERE datname = current_database()
                          )
                          AND CAST(classid AS bigint) = :highBits
                          AND CAST(objid AS bigint) = :lowBits
                          AND objsubid = 1
                          AND granted = :granted
                          AND (pid = pg_backend_pid()) = :granted
                    )
                    """)
                .param("highBits", FIRST_ADMIN_LOCK_KEY >>> 32)
                .param("lowBits", FIRST_ADMIN_LOCK_KEY & 0xFFFFFFFFL)
                .param("granted", granted)
                .query(Boolean.class)
                .single();
    }

    private boolean awaitBootstrapLockContention(
            Future<UUID> secondAttempt
    ) {
        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() < deadline) {
            if (hasBootstrapAdvisoryLock(false)) {
                return true;
            }

            if (secondAttempt.isDone()) {
                return false;
            }

            try {
                Thread.sleep(25);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Interrupted while observing bootstrap lock",
                        exception
                );
            }
        }

        return false;
    }

    private Long countBootstrapAudits() {
        return jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM audit_log
                    WHERE action = 'FIRST_ADMIN_BOOTSTRAPPED'
                    """)
                .query(Long.class)
                .single();
    }

    private UUID provisionTestAdmin() {
        return provisioningService.provision(
                "admin.bootstrap",
                "Bootstrap-Password!2026",
                "First Administrator",
                "EMP-0001",
                "admin@apexbank.com"
        );
    }

    private void assertBootstrapRolledBack() {
        assertThat(userAccountRepository.count()).isZero();
        assertThat(employeeRepository.count()).isZero();
        assertThat(countBootstrapAudits()).isZero();

        Long remainingLocks = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM pg_locks
                    WHERE locktype = 'advisory'
                      AND database = (
                          SELECT oid
                          FROM pg_database
                          WHERE datname = current_database()
                      )
                      AND CAST(classid AS bigint) = :highBits
                      AND CAST(objid AS bigint) = :lowBits
                      AND objsubid = 1
                    """)
                .param("highBits", FIRST_ADMIN_LOCK_KEY >>> 32)
                .param("lowBits", FIRST_ADMIN_LOCK_KEY & 0xFFFFFFFFL)
                .query(Long.class)
                .single();

        assertThat(remainingLocks)
                .as("Bootstrap advisory lock must be released")
                .isZero();
    }
}

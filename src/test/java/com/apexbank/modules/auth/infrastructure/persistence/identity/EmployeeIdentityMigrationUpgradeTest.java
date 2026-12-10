package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import java.math.BigDecimal;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class EmployeeIdentityMigrationUpgradeTest {
    @Autowired private DataSource dataSource;
    @Autowired private JdbcClient jdbc;
    @Autowired private PlatformTransactionManager transactions;

    @Test
    void upgradesV18ToCurrentSchemaWithExistingAdminAndCustomer() {
        String schema = createV18Schema();
        try {
            insertLegacyEmployee(schema, "ADMIN");
            UUID customerAccount = UUID.randomUUID();
            UUID customerId = UUID.randomUUID();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                        VALUES (:id, 'customer-upgrade', 'test-only-hash', 'CUSTOMER', 'ACTIVE', now(), now())
                        """).param("id", customerAccount).update();
                jdbc.sql("""
                        INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number,
                            address_line1, city, state, postal_code, country, created_at, updated_at)
                        VALUES (:id, :account, 'Upgrade Customer', DATE '1990-01-01', 'upgrade@example.test', '9876543000',
                            'Fixture Address', 'Pune', 'Maharashtra', '411001', 'IN', now(), now())
                        """).param("id", customerId).param("account", customerAccount).update();
            });
            var originalEmployees = employees(schema);
            var originalAccounts = accounts(schema);
            var originalCustomers = jdbc.sql("SELECT * FROM " + schema + ".customer").query().listOfRows();
            var originalChecksums = checksums(schema);

            var current = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                    .target("26").load();
            assertThat(current.migrate().migrationsExecuted).isEqualTo(8);
            current.validate();
            assertThat(current.info().current().getVersion().getVersion()).isEqualTo("26");
            assertThat(checksums(schema).subList(0, 18)).isEqualTo(originalChecksums);
            assertThat(employees(schema)).isEqualTo(originalEmployees);
            assertThat(accounts(schema)).isEqualTo(originalAccounts);
            assertThat(jdbc.sql("SELECT * FROM " + schema + ".customer").query().listOfRows())
                    .isEqualTo(originalCustomers);
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".branch").query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".bank_configuration").query(Long.class).single())
                    .isZero();
            assertThat(jdbc.sql("SELECT sum(balance) FROM " + schema + ".ledger_account")
                    .query(BigDecimal.class).single()).isEqualByComparingTo(BigDecimal.ZERO);
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void backfillsScheduledManagerGenerationWithoutChangingDeadlineOrAuthenticationRevision() {
        String schema = createV18Schema();
        try {
            UUID manager = insertLegacyEmployee(schema, "MANAGER");
            var configuration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
            configuration.target("23").load().migrate();
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.sql("SET LOCAL search_path TO " + schema).update();
                jdbc.sql("""
                        UPDATE employee SET status = 'DEACTIVATION_SCHEDULED',
                            deactivation_scheduled_at = now() + interval '15 days'
                        WHERE user_account_id = :id
                        """).param("id", manager).update();
            });
            var beforeEmployees = employees(schema);
            var beforeAccounts = accounts(schema);
            assertThat(configuration.target("24").load().migrate().migrationsExecuted).isEqualTo(1);
            assertThat(employees(schema)).isEqualTo(beforeEmployees);
            assertThat(accounts(schema)).isEqualTo(beforeAccounts);
            assertThat(jdbc.sql("SELECT deactivation_schedule_id FROM " + schema
                            + ".employee WHERE user_account_id = :id")
                    .param("id", manager).query(UUID.class).single()).isNotNull();
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void upgradesBothEmployeeRolesWithoutChangingIdentityOrAuthenticationRevision() {
        String schema = createV18Schema();
        try {
            UUID manager = insertLegacyEmployee(schema, "MANAGER");
            UUID admin = insertLegacyEmployee(schema, "ADMIN");
            var originalEmployees = employees(schema);
            var originalAccounts = accounts(schema);
            var originalChecksums = checksums(schema);
            jdbc.sql("INSERT INTO " + schema + ".bank_configuration " + """
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, initial_trust_score, created_at, updated_at)
                    VALUES (1, 6, 300, 5, 120, 30, 50, now(), now())
                    """).update();

            var current = flyway(schema);
            assertThat(current.migrate().migrationsExecuted).isEqualTo(2);
            current.validate();
            assertThat(current.info().current().getVersion().getVersion()).isEqualTo("20");
            assertThat(checksums(schema).subList(0, 18)).isEqualTo(originalChecksums);
            assertThat(employees(schema)).isEqualTo(originalEmployees);
            assertThat(accounts(schema)).isEqualTo(originalAccounts);
            assertThat(jdbc.sql("SELECT user_account_role FROM " + schema
                            + ".employee WHERE user_account_id = :id")
                    .param("id", manager).query(String.class).single()).isEqualTo("MANAGER");
            assertThat(jdbc.sql("SELECT user_account_role FROM " + schema
                            + ".employee WHERE user_account_id = :id")
                    .param("id", admin).query(String.class).single()).isEqualTo("ADMIN");
            assertThat(jdbc.sql("""
                    SELECT initial_trust_score FROM %s.bank_configuration
                    WHERE id = 1 AND otp_length = 6 AND initial_branch_funding IS NULL
                        AND manager_deactivation_grace_days IS NULL
                    """.formatted(schema)).query(Integer.class).single()).isEqualTo(50);
        } finally {
            dropSchema(schema);
        }
    }

    @Test
    void rejectsLegacyCustomerOwnedEmployeeAndLeavesLegacyStateIntact() {
        String schema = createV18Schema();
        try {
            insertLegacyEmployee(schema, "CUSTOMER");
            var originalEmployees = employees(schema);
            var originalAccounts = accounts(schema);

            assertThatThrownBy(() -> flyway(schema).migrate())
                    .isInstanceOf(FlywayException.class)
                    .hasMessageContaining("Employee identity has an incompatible account role");
            assertThat(employees(schema)).isEqualTo(originalEmployees);
            assertThat(accounts(schema)).isEqualTo(originalAccounts);
            assertThat(checksums(schema)).hasSize(18);
        } finally {
            dropSchema(schema);
        }
    }

    private String createV18Schema() {
        String schema = "employee_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema)
                .target("18").load().migrate();
        return schema;
    }

    private Flyway flyway(String schema) {
        return Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema).target("20").load();
    }

    private UUID insertLegacyEmployee(String schema, String role) {
        UUID accountId = UUID.randomUUID();
        jdbc.sql("INSERT INTO " + schema + ".user_account " + """
                (id, login_id, password_hash, role, status, created_at, updated_at)
                VALUES (:id, :login, 'test-only-hash', :role, 'ACTIVE', now(), now())
                """).param("id", accountId).param("login", "test-" + role).param("role", role).update();
        jdbc.sql("INSERT INTO " + schema + ".employee " + """
                (id, user_account_id, employee_number, full_name, email, status, created_at, updated_at)
                VALUES (:id, :accountId, :number, 'Test Employee', :email, 'ACTIVE', now(), now())
                """).param("id", UUID.randomUUID()).param("accountId", accountId)
                .param("number", "TEST-" + role).param("email", role + "@example.test").update();
        return accountId;
    }

    private java.util.List<java.util.Map<String, Object>> employees(String schema) {
        return jdbc.sql("""
                SELECT id, user_account_id, employee_number, full_name, email, status, deactivation_scheduled_at,
                       created_at, updated_at
                FROM %s.employee ORDER BY id
                """.formatted(schema)).query().listOfRows();
    }

    private java.util.List<java.util.Map<String, Object>> accounts(String schema) {
        return jdbc.sql("""
                SELECT id, login_id, password_hash, auth_revision, role, status, created_at, updated_at
                FROM %s.user_account ORDER BY id
                """.formatted(schema)).query().listOfRows();
    }

    private java.util.List<Integer> checksums(String schema) {
        return jdbc.sql("SELECT checksum FROM " + schema
                        + ".flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")
                .query(Integer.class).list();
    }

    private void dropSchema(String schema) {
        jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
    }
}

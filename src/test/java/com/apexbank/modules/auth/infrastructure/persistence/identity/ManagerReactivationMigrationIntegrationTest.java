package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class ManagerReactivationMigrationIntegrationTest {
    @Autowired private PostgreSQLContainer postgres;

    @Test
    void upgradesV79WithoutGrantingReactivationToHistoricalInactiveOrPendingManagers() {
        String schema = "manager_reactivation_upgrade";
        var data = dataSource(schema);
        var flyway = Flyway.configure().dataSource(data).defaultSchema(schema);
        assertThat(flyway.target("79").load().migrate().migrationsExecuted).isEqualTo(79);
        var jdbc = JdbcClient.create(data);
        UUID inactive = inactiveManager(jdbc);
        UUID pending = inactiveManager(jdbc);
        UUID instance = UUID.randomUUID();
        jdbc.sql("INSERT INTO pending_employee_provisioning VALUES (:instance, :pending, 2)")
                .param("instance", instance).param("pending", pending).update();
        var before = jdbc.sql("SELECT id, status, auth_revision FROM user_account ORDER BY id").query().listOfRows();

        var upgraded = flyway.target("80").load();
        assertThat(upgraded.migrate().migrationsExecuted).isOne();
        upgraded.validate();
        assertThat(jdbc.sql("SELECT id, status, auth_revision FROM user_account ORDER BY id").query().listOfRows())
                .isEqualTo(before);
        assertThat(jdbc.sql("SELECT count(*) FROM manager_reactivation_eligibility").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM pending_employee_provisioning
                WHERE id = :instance AND employee_id = :pending AND generation = 2 AND reenrollment_generation IS NULL
                """).param("instance", instance).param("pending", pending).query(Long.class).single()).isOne();
        assertThat(jdbc.sql("SELECT status FROM employee WHERE id = :id").param("id", inactive).query(String.class).single())
                .isEqualTo("INACTIVE");
    }

    @Test
    void appliesV80OnPristinePostgres17() {
        String schema = "manager_reactivation_pristine";
        var fresh = Flyway.configure().dataSource(dataSource(schema)).defaultSchema(schema).target("80").load();
        assertThat(fresh.migrate().migrationsExecuted).isEqualTo(80);
        fresh.validate();
    }

    private static UUID inactiveManager(JdbcClient jdbc) {
        UUID account = UUID.randomUUID();
        UUID employee = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                VALUES (:id, :login, 'fixture', 'MANAGER', 'INACTIVE', now(), now())
                """).param("id", account).param("login", account.toString()).update();
        jdbc.sql("""
                INSERT INTO employee (id, user_account_id, user_account_role, employee_number, full_name, email, status,
                    created_at, updated_at)
                VALUES (:id, :account, 'MANAGER', :number, 'Historical Manager', :email, 'INACTIVE', now(), now())
                """).param("id", employee).param("account", account).param("number", employee.toString().substring(0, 24))
                .param("email", employee + "@example.test").update();
        return employee;
    }

    private PGSimpleDataSource dataSource(String schema) {
        var data = new PGSimpleDataSource();
        data.setUrl(postgres.getJdbcUrl());
        data.setUser(postgres.getUsername());
        data.setPassword(postgres.getPassword());
        data.setCurrentSchema(schema);
        return data;
    }
}

package com.apexbank.modules.auth.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class EmployeeRecoveryMigrationIntegrationTest {
    @Autowired private PostgreSQLContainer postgres;

    @Test
    void upgradesPopulatedV78AndPreservesRecoveryRows() {
        var data = dataSource("employee_recovery_upgrade");
        var configuration = Flyway.configure().dataSource(data).defaultSchema("employee_recovery_upgrade");
        assertThat(configuration.target("78").load().migrate().migrationsExecuted).isEqualTo(78);
        var jdbc = JdbcClient.create(data);
        UUID historical = insertDecoy(jdbc, "FORGOT_USER_ID", "{}");
        var original = jdbc.sql("SELECT * FROM otp_challenge WHERE id = :id")
                .param("id", historical).query().singleRow();

        var migration = configuration.target("79").load();
        assertThat(migration.migrate().migrationsExecuted).isOne();
        migration.validate();
        assertThat(jdbc.sql("SELECT * FROM otp_challenge WHERE id = :id")
                .param("id", historical).query().singleRow()).isEqualTo(original);

        assertThatThrownBy(() -> insertDecoy(jdbc, "EMPLOYEE_FORGOT_PASSWORD", "{}"))
                .isInstanceOf(DataIntegrityViolationException.class);
        UUID employeeDecoy = insertDecoy(jdbc, "EMPLOYEE_FORGOT_PASSWORD", """
                {"recoveryIdentityDigest":"%s","recoveryRateLimitDigest":"%s"}
                """.formatted("a".repeat(64), "b".repeat(64)));
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE otp_challenge SET status = 'VERIFIED', verified_at = updated_at WHERE id = :id
                """).param("id", employeeDecoy).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void appliesV79OnPristinePostgres17() {
        var fresh = Flyway.configure().dataSource(dataSource("employee_recovery_pristine"))
                .defaultSchema("employee_recovery_pristine").target("79").load();
        assertThat(fresh.migrate().migrationsExecuted).isEqualTo(79);
        fresh.validate();
    }

    private PGSimpleDataSource dataSource(String schema) {
        var data = new PGSimpleDataSource();
        data.setUrl(postgres.getJdbcUrl());
        data.setUser(postgres.getUsername());
        data.setPassword(postgres.getPassword());
        data.setCurrentSchema(schema);
        return data;
    }

    private static UUID insertDecoy(JdbcClient jdbc, String purpose, String binding) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO otp_challenge (id, challenge_reference, purpose, context_payload, code_hash, status,
                    attempt_count, expires_at, created_at, updated_at, last_code_issued_at)
                VALUES (:id, :reference, :purpose, CAST(:binding AS jsonb), 'test-only-hash', 'PENDING',
                    0, now() + INTERVAL '180 seconds', now(), now(), now())
                """).param("id", id).param("reference", UUID.randomUUID()).param("purpose", purpose)
                .param("binding", binding).update();
        return id;
    }
}

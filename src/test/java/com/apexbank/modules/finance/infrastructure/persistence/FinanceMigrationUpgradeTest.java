package com.apexbank.modules.finance.infrastructure.persistence;

import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

import com.apexbank.TestcontainersConfiguration;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class FinanceMigrationUpgradeTest {
    @Autowired private DataSource dataSource;
    @Autowired private JdbcClient jdbc;

    @Test
    void upgradesV14WithExistingRecordsAndZeroOpeningCapital() {
        String schema = "finance_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var configuration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            configuration.target("14").load().migrate();
            var baseline = migrationChecksums(schema);
            assertThat(baseline).hasSize(14);
            UUID account = UUID.randomUUID();
            jdbc.sql("INSERT INTO " + schema + ".user_account " + """
                    (id, login_id, password_hash, role, status, created_at, updated_at)
                    VALUES (:id, 'upgrade-fixture', 'test-only-hash', 'ADMIN', 'ACTIVE', now(), now())
                    """).param("id", account).update();

            var current = configuration.target("18").load();
            assertThat(current.migrate().migrationsExecuted).isEqualTo(4);
            current.validate();
            assertThat(current.info().current().getVersion().getVersion()).isEqualTo("18");
            assertThat(migrationChecksums(schema).subList(0, baseline.size())).isEqualTo(baseline);
            assertThat(jdbc.sql("SELECT login_id FROM " + schema + ".user_account WHERE id = :id")
                    .param("id", account).query(String.class).single()).isEqualTo("upgrade-fixture");
            assertThat(jdbc.sql("SELECT account_code FROM " + schema + ".ledger_account WHERE balance = 0 ORDER BY account_code")
                    .query(String.class).list()).containsExactly("CENTRAL_FUNDING", "SYSTEM_CAPITAL");
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".financial_transaction")
                    .query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".ledger_entry").query(Long.class).single()).isZero();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private java.util.List<Map<String, Object>> migrationChecksums(String schema) {
        return jdbc.sql("SELECT version, checksum FROM " + schema
                        + ".flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")
                .query().listOfRows();
    }
}

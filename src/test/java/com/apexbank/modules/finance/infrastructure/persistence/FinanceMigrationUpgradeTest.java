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
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Test
    void indexesPristinePostgres17AndPreservesThePopulatedV80Journal() {
        assertThat(activityIndex("public")).isTrue();
        String schema = "finance_activity_upgrade";
        var configuration = Flyway.configure().dataSource(dataSource).defaultSchema(schema);
        assertThat(configuration.target("80").load().migrate().migrationsExecuted).isEqualTo(80);
        var baseline = migrationChecksums(schema);
        UUID event = UUID.randomUUID();
        new TransactionTemplate(new JdbcTransactionManager(dataSource)).executeWithoutResult(tx -> {
            jdbc.sql("SET LOCAL search_path TO " + schema + ", public").update();
            jdbc.sql("""
                    INSERT INTO financial_transaction (id, transaction_reference, transaction_type, status, amount, transaction_at,
                        created_at, remark, failure_reason)
                    VALUES (:id, 'FT-HISTORICAL-INJECTION', 'CENTRAL_FUND_INJECTION', 'SUCCESS', 7.25, now(), now(), 'Fixture', NULL),
                           (gen_random_uuid(), 'FT-HISTORICAL-DECLINE', 'CENTRAL_FUND_INJECTION', 'FAILED', 9.50, now(), now(), NULL, 'Fixture')
                    """).param("id", event).update();
            jdbc.sql("""
                    INSERT INTO transaction_party (id, financial_transaction_id, party_type, party_reference, display_snapshot)
                    VALUES (gen_random_uuid(), :id, 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', 'Fixture ledger')
                    """).param("id", event).update();
            jdbc.sql("""
                    INSERT INTO ledger_entry (id, financial_transaction_id, ledger_account_id, entry_type, amount, entry_at)
                    SELECT gen_random_uuid(), :id, id, CASE account_code WHEN 'CENTRAL_FUNDING' THEN 'DEBIT' ELSE 'CREDIT' END,
                           7.25, now()
                    FROM ledger_account WHERE account_code IN ('CENTRAL_FUNDING', 'SYSTEM_CAPITAL')
                    """).param("id", event).update();
            jdbc.sql("INSERT INTO central_ledger_movement VALUES (:id, 0.00, 7.25)").param("id", event).update();
            jdbc.sql("UPDATE ledger_account SET balance = 7.25, updated_at = now() WHERE account_code IN ('CENTRAL_FUNDING', 'SYSTEM_CAPITAL')")
                    .update();
        });
        var before = jdbc.sql("SELECT * FROM " + schema + ".financial_transaction ORDER BY id").query().listOfRows();
        var journal = jdbc.sql("SELECT * FROM " + schema + ".ledger_entry ORDER BY id").query().listOfRows();
        var movement = jdbc.sql("SELECT * FROM " + schema + ".central_ledger_movement").query().listOfRows();
        var upgraded = configuration.target("81").load();
        assertThat(upgraded.migrate().migrationsExecuted).isOne();
        upgraded.validate();
        assertThat(activityIndex(schema)).isTrue();
        assertThat(migrationChecksums(schema).subList(0, baseline.size())).isEqualTo(baseline);
        assertThat(jdbc.sql("SELECT * FROM " + schema + ".financial_transaction ORDER BY id").query().listOfRows()).isEqualTo(before);
        assertThat(jdbc.sql("SELECT * FROM " + schema + ".ledger_entry ORDER BY id").query().listOfRows()).isEqualTo(journal);
        assertThat(jdbc.sql("SELECT * FROM " + schema + ".central_ledger_movement").query().listOfRows()).isEqualTo(movement);
        assertThatThrownBy(() -> jdbc.sql("UPDATE " + schema + ".financial_transaction SET amount = amount + 1").update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private boolean activityIndex(String schema) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM pg_indexes WHERE schemaname = :schema
                    AND tablename = 'financial_transaction' AND indexname = 'ix_financial_transaction_activity'
                    AND indexdef LIKE '%(status, transaction_at DESC, id DESC) INCLUDE (transaction_type)')
                """).param("schema", schema).query(Boolean.class).single();
    }

    private java.util.List<Map<String, Object>> migrationChecksums(String schema) {
        return jdbc.sql("SELECT version, checksum FROM " + schema
                        + ".flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")
                .query().listOfRows();
    }
}

package com.apexbank.modules.statement;

import com.apexbank.TestcontainersConfiguration;
import javax.sql.DataSource;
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
class StatementMigrationIntegrationTest {
    @Autowired private DataSource dataSource;
    @Autowired private PostgreSQLContainer postgres;

    @Test
    void upgradesPopulatedV88WithoutChangingPolicyHistoryOrExistingValues() {
        String schema = "statement_upgrade";
        Flyway.configure().dataSource(dataSource).schemas(schema).target("88").load().migrate();
        var source = new PGSimpleDataSource();
        source.setUrl(postgres.getJdbcUrl());
        source.setUser(postgres.getUsername());
        source.setPassword(postgres.getPassword());
        source.setCurrentSchema(schema);
        var jdbc = JdbcClient.create(source);
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, notification_retention_days, created_at, updated_at)
                VALUES (1, 7, 300, 5, 120, 30, 29, now(), now())
                ON CONFLICT (id) DO UPDATE SET otp_length = 7, notification_retention_days = 29
                """).update();
        String before = jdbc.sql("SELECT to_jsonb(c)::text FROM bank_configuration c").query(String.class).single();
        String historySql = "SELECT jsonb_agg(to_jsonb(h) ORDER BY version)::text FROM configuration_history h";
        String history = jdbc.sql(historySql).query(String.class).single();

        var latest = Flyway.configure().dataSource(dataSource).schemas(schema).load();
        int pending = latest.info().pending().length;
        assertThat(latest.migrate().migrationsExecuted).isEqualTo(pending);
        latest.validate();
        assertThat(jdbc.sql("""
                SELECT (to_jsonb(c) - 'statement_generation_hour_ist' - 'statement_request_retention_days'
                    - 'authentication_cleanup_hour_ist' - 'authentication_cleanup_interval_days'
                    - 'request_cleanup_hour_ist' - 'request_cleanup_interval_days')::text
                FROM bank_configuration c
                """).query(String.class).single()).isEqualTo(before);
        assertThat(jdbc.sql(historySql).query(String.class).single()).isEqualTo(history);
        assertThat(jdbc.sql("SELECT statement_generation_hour_ist FROM bank_configuration").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT statement_request_retention_days FROM bank_configuration").query(Integer.class).single()).isEqualTo(7);
        assertThat(jdbc.sql("SELECT count(*) FROM statement_request").query(Long.class).single()).isZero();
    }
}

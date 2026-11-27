package com.apexbank.modules.audit.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
class AuditLogSchemaIntegrationTest {

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void flywayV3CreatesHistoricalAuditTableWithEntityLookupIndex() {
        Boolean migrationApplied = jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM flyway_schema_history
                            WHERE version = '3'
                              AND script = 'V3__create_audit_log.sql'
                              AND success = true
                        )
                        """)
                .query(Boolean.class)
                .single();

        assertThat(migrationApplied).isTrue();

        Map<String, String> columnTypes = jdbcClient.sql("""
                        SELECT column_name, udt_name
                        FROM information_schema.columns
                        WHERE table_schema = 'public'
                          AND table_name = 'audit_log'
                        """)
                .query((rs, rowNum) -> Map.entry(
                        rs.getString("column_name"),
                        rs.getString("udt_name")
                ))
                .list()
                .stream()
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue
                ));

        assertThat(columnTypes)
                .containsEntry("id", "uuid")
                .containsEntry("user_account_id", "uuid")
                .containsEntry("actor_role", "varchar")
                .containsEntry("branch_id", "uuid")
                .containsEntry("action", "varchar")
                .containsEntry("entity_type", "varchar")
                .containsEntry("entity_id", "varchar")
                .containsEntry("old_state", "jsonb")
                .containsEntry("new_state", "jsonb")
                .containsEntry("reason", "text")
                .containsEntry("created_at", "timestamptz");

        Boolean entityLookupIndexExists = jdbcClient.sql("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM pg_indexes
                            WHERE schemaname = 'public'
                              AND tablename = 'audit_log'
                              AND indexdef LIKE
                                  '%(entity_type, entity_id, created_at)%'
                        )
                        """)
                .query(Boolean.class)
                .single();

        assertThat(entityLookupIndexExists).isTrue();
    }
}
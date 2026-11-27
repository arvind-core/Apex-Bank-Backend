package com.apexbank.modules.audit.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.audit.domain.AuditLog;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class AuditLogPersistenceIntegrationTest {

    @Autowired
    private AuditLogRepository auditLogRepository;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void persistsSystemGeneratedAuditEvent() {
        Instant occurredAt = Instant.parse("2026-11-24T00:00:00Z");
        String entityId = UUID.randomUUID().toString();

        AuditLog event = AuditLog.createSystemEvent(
                "ACCOUNT_LOCKED",
                "USER_ACCOUNT",
                entityId,
                occurredAt
        );

        AuditLog saved = auditLogRepository.saveAndFlush(event);

        assertThat(saved.getId()).isNotNull();

        Long matchingRows = jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM audit_log
                        WHERE id = :id
                          AND action = 'ACCOUNT_LOCKED'
                          AND entity_type = 'USER_ACCOUNT'
                          AND entity_id = :entityId
                          AND created_at = :createdAt
                          AND user_account_id IS NULL
                          AND actor_role IS NULL
                          AND branch_id IS NULL
                          AND old_state IS NULL
                          AND new_state IS NULL
                          AND reason IS NULL
                        """)
                .param("id", saved.getId())
                .param("entityId", entityId)
                .param("createdAt", Timestamp.from(occurredAt))
                .query(Long.class)
                .single();

        assertThat(matchingRows).isEqualTo(1L);
    }

    @Test
    void persistsAuditEventWithActorAndBranchSnapshot() {
        UUID actorId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        String entityId = UUID.randomUUID().toString();
        Instant occurredAt = Instant.parse("2026-11-24T05:00:00Z");

        AuditLog event = AuditLog.createActorEvent(
                actorId,
                "ADMIN",
                branchId,
                "EMPLOYEE_DEACTIVATED",
                "EMPLOYEE",
                entityId,
                occurredAt
        );

        AuditLog saved = auditLogRepository.saveAndFlush(event);

        Long matchingRows = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM audit_log
                    WHERE id = :id
                      AND user_account_id = :actorId
                      AND actor_role = 'ADMIN'
                      AND branch_id = :branchId
                      AND action = 'EMPLOYEE_DEACTIVATED'
                      AND entity_type = 'EMPLOYEE'
                      AND entity_id = :entityId
                      AND created_at = :createdAt
                    """)
                .param("id", saved.getId())
                .param("actorId", actorId)
                .param("branchId", branchId)
                .param("entityId", entityId)
                .param("createdAt", java.sql.Timestamp.from(occurredAt))
                .query(Long.class)
                .single();

        assertThat(matchingRows).isEqualTo(1L);
    }
}
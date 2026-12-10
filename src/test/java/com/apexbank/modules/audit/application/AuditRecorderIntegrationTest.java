package com.apexbank.modules.audit.application;

import com.apexbank.TestcontainersConfiguration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.IllegalTransactionStateException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
class AuditRecorderIntegrationTest {

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void auditRecordCommitsOrRollsBackWithCallerTransaction() {
        String committedEntityId = UUID.randomUUID().toString();
        String rolledBackEntityId = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(status ->
                auditRecorder.recordSystemEvent(
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        committedEntityId
                )
        );

        assertThat(countAuditRecords(committedEntityId))
                .isEqualTo(1L);

        transactionTemplate.executeWithoutResult(status -> {
            auditRecorder.recordSystemEvent(
                    "ACCOUNT_LOCKED",
                    "USER_ACCOUNT",
                    rolledBackEntityId
            );

            status.setRollbackOnly();
        });

        assertThat(countAuditRecords(rolledBackEntityId))
                .isZero();
    }

    private Long countAuditRecords(String entityId) {
        return jdbcClient.sql("""
                        SELECT COUNT(*)
                        FROM audit_log
                        WHERE action = 'ACCOUNT_LOCKED'
                          AND entity_type = 'USER_ACCOUNT'
                          AND entity_id = :entityId
                        """)
                .param("entityId", entityId)
                .query(Long.class)
                .single();
    }

    @Test
    void recordsActorEventWithRoleAndBranchSnapshot() {
        UUID actorId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        String employeeId = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(status ->
                auditRecorder.recordActorEvent(
                        actorId,
                        "ADMIN",
                        branchId,
                        "EMPLOYEE_DEACTIVATED",
                        "EMPLOYEE",
                        employeeId
                )
        );

        Long matchingRows = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM audit_log
                    WHERE user_account_id = :actorId
                      AND actor_role = 'ADMIN'
                      AND branch_id = :branchId
                      AND action = 'EMPLOYEE_DEACTIVATED'
                      AND entity_type = 'EMPLOYEE'
                      AND entity_id = :employeeId
                      AND created_at IS NOT NULL
                    """)
                .param("actorId", actorId)
                .param("branchId", branchId)
                .param("employeeId", employeeId)
                .query(Long.class)
                .single();

        assertThat(matchingRows).isEqualTo(1L);
    }

    @Test
    void recordsActorEventWithHistoricalStateAndReason() {
        UUID actorId = UUID.randomUUID();
        UUID branchId = UUID.randomUUID();
        String employeeId = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(status ->
                auditRecorder.recordActorEvent(
                        actorId,
                        "ADMIN",
                        branchId,
                        "EMPLOYEE_DEACTIVATED",
                        "EMPLOYEE",
                        employeeId,
                        AuditState.status("ACTIVE"),
                        AuditState.status("INACTIVE"),
                        "Employment terminated"
                )
        );

        Long matchingRows = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM audit_log
                    WHERE user_account_id = :actorId
                      AND actor_role = 'ADMIN'
                      AND branch_id = :branchId
                      AND action = 'EMPLOYEE_DEACTIVATED'
                      AND entity_type = 'EMPLOYEE'
                      AND entity_id = :employeeId
                      AND old_state = CAST(:oldState AS JSONB)
                      AND new_state = CAST(:newState AS JSONB)
                      AND reason = :reason
                      AND created_at IS NOT NULL
                    """)
                .param("actorId", actorId)
                .param("branchId", branchId)
                .param("employeeId", employeeId)
                .param("oldState", "{\"status\":\"ACTIVE\"}")
                .param("newState", "{\"status\":\"INACTIVE\"}")
                .param("reason", "Employment terminated")
                .query(Long.class)
                .single();

        assertThat(matchingRows).isEqualTo(1L);
    }

    @Test
    void recordsSystemEventWithHistoricalStateAndReason() {
        String employeeId = UUID.randomUUID().toString();

        transactionTemplate.executeWithoutResult(status ->
                auditRecorder.recordSystemEvent(
                        "EMPLOYEE_DEACTIVATED",
                        "EMPLOYEE",
                        employeeId,
                        AuditState.status("DEACTIVATION_SCHEDULED"),
                        AuditState.status("INACTIVE"),
                        "Scheduled deactivation deadline reached"
                )
        );

        Long matchingRows = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM audit_log
                    WHERE user_account_id IS NULL
                      AND actor_role IS NULL
                      AND branch_id IS NULL
                      AND action = 'EMPLOYEE_DEACTIVATED'
                      AND entity_type = 'EMPLOYEE'
                      AND entity_id = :employeeId
                      AND old_state = CAST(:oldState AS JSONB)
                      AND new_state = CAST(:newState AS JSONB)
                      AND reason = :reason
                      AND created_at IS NOT NULL
                    """)
                .param("employeeId", employeeId)
                .param("oldState",
                        "{\"status\":\"DEACTIVATION_SCHEDULED\"}")
                .param("newState", "{\"status\":\"INACTIVE\"}")
                .param("reason",
                        "Scheduled deactivation deadline reached")
                .query(Long.class)
                .single();

        assertThat(matchingRows).isEqualTo(1L);
    }

    @Test
    void rejectsAuditRecordingWithoutActiveTransaction() {
        UUID actorId = UUID.randomUUID();
        String entityId = UUID.randomUUID().toString();

        assertThatThrownBy(() ->
                auditRecorder.recordSystemEvent(
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        entityId
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                auditRecorder.recordActorEvent(
                        actorId,
                        "ADMIN",
                        null,
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        entityId
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                auditRecorder.recordSystemEvent(
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        entityId,
                        AuditState.status("ACTIVE"),
                        AuditState.status("LOCKED"),
                        null
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThatThrownBy(() ->
                auditRecorder.recordActorEvent(
                        actorId,
                        "ADMIN",
                        null,
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        entityId,
                        AuditState.status("ACTIVE"),
                        AuditState.status("LOCKED"),
                        null
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThat(countAuditRecords(entityId)).isZero();
    }
}
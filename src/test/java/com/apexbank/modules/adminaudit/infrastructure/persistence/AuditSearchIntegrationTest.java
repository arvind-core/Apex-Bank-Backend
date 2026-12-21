package com.apexbank.modules.adminaudit.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.adminaudit.application.AuditEvent;
import com.apexbank.modules.adminaudit.application.AuditFilters;
import com.apexbank.modules.adminaudit.application.AuditFilters.Order;
import com.apexbank.modules.adminaudit.application.AuditFilters.Role;
import com.apexbank.modules.adminaudit.application.ReadAuditLogs;
import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class AuditSearchIntegrationTest {
    private static final Instant WHEN = Instant.parse("2026-11-24T00:00:00Z");
    @MockitoBean private CurrentIdentityService identities;
    @Autowired private JdbcClient jdbc;
    @Autowired private ReadAuditLogs logs;
    private final AuthenticatedIdentity admin = mock(AuthenticatedIdentity.class);

    @Test
    void intersectsFiltersAndUsesMatchingTieOrderAndStableTotals() {
        UUID actor = UUID.randomUUID();
        UUID branch = UUID.randomUUID();
        UUID first = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID last = UUID.fromString("f0000000-0000-0000-0000-000000000001");
        insert(first, actor, branch, "OPENED", "opaque:खाता", WHEN);
        insert(last, actor, branch, "OPENED", "opaque:खाता", WHEN);
        insert(UUID.randomUUID(), actor, branch, "OPENED", "opaque:खाता", WHEN.minusSeconds(1));
        insert(UUID.randomUUID(), actor, branch, "OPENED", "opaque:खाता", WHEN.plusSeconds(1));
        insert(UUID.randomUUID(), actor, branch, "CLOSED", "opaque:खाता", WHEN);
        insert(UUID.randomUUID(), actor, null, "OPENED", "opaque:खाता", WHEN);

        var descending = new AuditFilters(actor, Role.ADMIN, "ACCOUNT", "opaque:खाता", "OPENED", branch,
                WHEN, WHEN.plusSeconds(1), Order.DESC);
        var page = logs.search(admin, descending, 0, 1);
        assertThat(page.items()).extracting(AuditEvent::auditLogId).containsExactly(last);
        assertThat(page.totalElements()).isEqualTo(2);
        assertThat(page.totalPages()).isEqualTo(2);
        assertThat(logs.search(admin, descending, 1, 1).items()).extracting(AuditEvent::auditLogId).containsExactly(first);
        assertThat(logs.search(admin, descending, 2, 1).totalElements()).isEqualTo(2);
        assertThat(logs.search(admin, descending, 2, 1).items()).isEmpty();

        var ascending = new AuditFilters(actor, Role.ADMIN, "ACCOUNT", "opaque:खाता", "OPENED", branch,
                WHEN.minusNanos(1), WHEN.plusNanos(1), Order.ASC);
        assertThat(logs.search(admin, ascending, 0, 20).items()).extracting(AuditEvent::auditLogId)
                .containsExactly(first, last);
    }

    @Test
    void historicalDetailOmitUnrecognizedValuesAndPreservesNullContext() {
        UUID id = UUID.randomUUID();
        insert(id, null, null, "LEGACY", "legacy:7", WHEN);

        var system = new AuditFilters(null, Role.SYSTEM, "ACCOUNT", null, null, null, WHEN, WHEN.plusSeconds(1),
                Order.DESC);
        var event = logs.search(admin, system, 0, 20).items().getFirst();
        assertThat(event.auditLogId()).isEqualTo(id);
        assertThat(event.actorId()).isNull();
        assertThat(event.role()).isNull();
        assertThat(event.branchId()).isNull();

        var detail = logs.detail(admin, id);
        assertThat(detail.oldState()).isEqualTo(java.util.Map.of("status", "ACTIVE"));
        assertThat(detail.newState()).isNull();
        assertThat(detail.reason()).isNull();
        verify(identities, org.mockito.Mockito.times(2)).requireEligibleAdmin(admin);
        assertThatThrownBy(() -> logs.detail(admin, UUID.randomUUID())).isInstanceOfSatisfying(ApexBankException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("AUDIT_LOG_NOT_FOUND"));
    }

    private void insert(UUID id, UUID actor, UUID branch, String action, String entity, Instant when) {
        jdbc.sql("""
                INSERT INTO audit_log
                    (id, user_account_id, actor_role, branch_id, action, entity_type, entity_id, created_at,
                     old_state, new_state, reason)
                VALUES (:id, :actor, :role, :branch, :action, 'ACCOUNT', :entity, :when,
                        '{"password":"synthetic-legacy","status":"ACTIVE"}',
                        '{"status":"unknown-legacy","other":"synthetic-legacy"}', 'arbitrary legacy text')
                """)
                .param("id", id).param("actor", actor).param("role", actor == null ? null : "ADMIN")
                .param("branch", branch).param("action", action).param("entity", entity)
                .param("when", when.atOffset(ZoneOffset.UTC)).update();
    }
}

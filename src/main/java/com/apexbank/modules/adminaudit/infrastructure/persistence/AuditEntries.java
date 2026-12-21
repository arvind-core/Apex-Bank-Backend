package com.apexbank.modules.adminaudit.infrastructure.persistence;

import com.apexbank.modules.adminaudit.application.AuditEvent;
import com.apexbank.modules.adminaudit.application.AuditFilters;
import com.apexbank.modules.audit.domain.AuditStatePolicy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class AuditEntries {
    private static final String METADATA = """
            a.id, a.user_account_id, a.actor_role, a.branch_id,
            a.entity_type, a.entity_id, a.action, a.created_at
            """;
    private static final String DETAIL = """
            , a.old_state ->> 'status' AS old_status,
              a.new_state ->> 'status' AS new_status,
              CASE WHEN a.entity_type = 'BRANCH_DECOMMISSION' AND a.action = 'BRANCH_DECOMMISSION_FAILED'
                        AND a.reason = 'MANUAL_REVIEW_REQUIRED'
                   THEN 'MANUAL_REVIEW_REQUIRED' END AS reason_code
            """;

    private final JdbcClient jdbc;

    public long count(AuditFilters filters) {
        var match = match(filters);
        return jdbc.sql("SELECT count(*)" + match.sql()).paramSource(match.params()).query(Long.class).single();
    }

    public List<AuditEvent> page(AuditFilters filters, int limit, long offset) {
        var match = match(filters);
        return jdbc.sql("SELECT " + METADATA + match.sql() + order(filters.sort()) + " LIMIT :limit OFFSET :offset")
                .paramSource(match.params().addValue("limit", limit).addValue("offset", offset))
                .query(AuditEntries::item).list();
    }

    public List<UUID> selectIds(AuditFilters filters, int limit) {
        var match = match(filters);
        return jdbc.sql("SELECT a.id" + match.sql() + order(filters.sort()) + " LIMIT :limit")
                .paramSource(match.params().addValue("limit", limit)).query(UUID.class).list();
    }

    public List<AuditEvent> selectedEvents(UUID exportId) {
        return jdbc.sql("SELECT " + METADATA + """
                FROM audit_export_selection s JOIN audit_log a ON a.id = s.audit_log_id
                WHERE s.export_id = :id ORDER BY s.ordinal
                """).param("id", exportId).query(AuditEntries::item).list();
    }

    public boolean hasExportReceipt(UUID actor, UUID exportId) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM audit_log
                    WHERE entity_type = 'AUDIT_EXPORT' AND entity_id = :id
                        AND action = 'AUDIT_EXPORT_REQUESTED' AND user_account_id = :actor
                )
                """).param("id", exportId.toString()).param("actor", actor).query(Boolean.class).single();
    }

    public Optional<AuditEvent.Detail> detail(UUID id) {
        return jdbc.sql("SELECT " + METADATA + DETAIL + " FROM audit_log a WHERE a.id = :id").param("id", id)
                .query((row, index) -> new AuditEvent.Detail(item(row, index), safeState(row.getString("old_status")),
                        safeState(row.getString("new_status")), row.getString("reason_code"))).optional();
    }

    private static AuditEvent item(ResultSet row, int index) throws SQLException {
        return new AuditEvent(row.getObject("id", UUID.class), row.getObject("user_account_id", UUID.class),
                row.getString("actor_role"), row.getObject("branch_id", UUID.class),
                row.getString("entity_type"), row.getString("entity_id"), row.getString("action"),
                row.getObject("created_at", OffsetDateTime.class).toInstant());
    }

    private static Map<String, String> safeState(String status) {
        return AuditStatePolicy.isSummaryStatus(status) ? Map.of("status", status) : null;
    }

    private static String order(AuditFilters.Order order) {
        return order == AuditFilters.Order.ASC ? " ORDER BY a.created_at ASC, a.id ASC"
                : " ORDER BY a.created_at DESC, a.id DESC";
    }

    private static Match match(AuditFilters filters) {
        var sql = new StringBuilder(" FROM audit_log a WHERE TRUE");
        var params = new MapSqlParameterSource();
        bind(sql, params, " AND a.user_account_id = :actorId", "actorId", filters.actorId());
        if (filters.role() == AuditFilters.Role.SYSTEM) {
            sql.append(" AND a.user_account_id IS NULL");
        } else if (filters.role() != null) {
            bind(sql, params, " AND a.actor_role = :role", "role", filters.role().name());
        }
        bind(sql, params, " AND a.entity_type = :entityType", "entityType", filters.entityType());
        bind(sql, params, " AND a.entity_id = :entityId", "entityId", filters.entityId());
        bind(sql, params, " AND a.action = :action", "action", filters.action());
        bind(sql, params, " AND a.branch_id = :branchId", "branchId", filters.branchId());
        bind(sql, params, " AND a.created_at >= :from", "from", databaseBoundary(filters.from()));
        bind(sql, params, " AND a.created_at < :to", "to", databaseBoundary(filters.to()));
        return new Match(sql.toString(), params);
    }

    private static OffsetDateTime databaseBoundary(Instant instant) {
        if (instant == null) {
            return null;
        }
        // PostgreSQL timestamps have microsecond precision. Ceiling preserves both half-open comparisons.
        Instant micros = instant.truncatedTo(ChronoUnit.MICROS);
        return (micros.equals(instant) ? micros : micros.plus(1, ChronoUnit.MICROS)).atOffset(ZoneOffset.UTC);
    }

    private static void bind(StringBuilder sql, MapSqlParameterSource params, String predicate, String name, Object value) {
        if (value != null) {
            sql.append(predicate);
            params.addValue(name, value);
        }
    }

    private record Match(String sql, MapSqlParameterSource params) {}

}

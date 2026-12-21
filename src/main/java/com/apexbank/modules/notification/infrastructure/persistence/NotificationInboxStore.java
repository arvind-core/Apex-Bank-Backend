package com.apexbank.modules.notification.infrastructure.persistence;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService.Identity;
import com.apexbank.modules.notification.application.NotificationInbox.Filters;
import com.apexbank.modules.notification.application.NotificationInbox.Item;
import com.apexbank.modules.notification.application.NotificationInbox.Priority;
import com.apexbank.shared.notification.NotificationType;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class NotificationInboxStore {
    private static final String COLUMNS = """
            n.id, n.priority, n.read_at, n.type, n.title, n.message, n.created_at, n.valid_until, n.deep_link
            """;
    static final String PINNED = """
            n.type = 'FUNDING_REQUEST_PENDING' AND EXISTS (
                SELECT 1 FROM branch_funding_request f WHERE f.id = n.reference_id AND f.status = 'PENDING')
            """;
    static final String BRANCH_SCOPE = """
            n.branch_id IS NULL OR EXISTS (
                SELECT 1 FROM branch_manager_assignment a JOIN employee e ON e.id = a.manager_id
                WHERE a.branch_id = n.branch_id AND a.status = 'ACTIVE' AND e.user_account_id = n.recipient_id)
            """;
    private static final String VISIBLE = """
            n.recipient_id = :recipient AND (
                n.valid_until > transaction_timestamp() OR (:role = 'ADMIN' AND (%s))
            ) AND (:role <> 'MANAGER' OR (%s))
            """.formatted(PINNED, BRANCH_SCOPE);
    private static final String FILTERS = """
            AND (CAST(:read AS boolean) IS NULL OR (n.read_at IS NOT NULL) = :read)
            AND (CAST(:priority AS varchar) IS NULL OR n.priority = :priority)
            AND (CAST(:type AS varchar) IS NULL OR n.type = :type)
            AND (CAST(:fromTime AS timestamptz) IS NULL OR n.created_at >= :fromTime)
            AND (CAST(:untilTime AS timestamptz) IS NULL OR n.created_at < :untilTime)
            """;
    private static final RowMapper<Item> ITEM = (row, index) -> new Item(
            row.getObject("id", UUID.class), Priority.valueOf(row.getString("priority")),
            row.getObject("read_at") != null, NotificationType.valueOf(row.getString("type")),
            row.getString("title"), row.getString("message"),
            row.getObject("created_at", OffsetDateTime.class).toInstant(),
            row.getObject("valid_until", OffsetDateTime.class).toInstant(), row.getString("deep_link"));

    private final JdbcClient jdbc;

    public long count(Identity actor, Filters filters) {
        return filtered("SELECT count(*) FROM notification n WHERE " + VISIBLE + FILTERS, actor, filters)
                .query(Long.class).single();
    }

    public List<Item> page(Identity actor, Filters filters, long offset) {
        return filtered("SELECT " + COLUMNS + " FROM notification n WHERE " + VISIBLE + FILTERS
                + "ORDER BY n.created_at DESC, n.id DESC LIMIT :size OFFSET :offset", actor, filters)
                .param("size", filters.pageSize()).param("offset", offset).query(ITEM).list();
    }

    public Optional<Item> find(Identity actor, UUID id) {
        return forActor("SELECT " + COLUMNS + " FROM notification n WHERE " + VISIBLE + " AND n.id = :id", actor)
                .param("id", id).query(ITEM).optional();
    }

    public Optional<Item> markRead(Identity actor, UUID id) {
        var updated = forActor("""
                UPDATE notification n SET read_at = greatest(transaction_timestamp(), n.created_at)
                WHERE n.id = :id AND n.read_at IS NULL AND
                """ + VISIBLE + " RETURNING " + COLUMNS, actor).param("id", id).query(ITEM).optional();
        return updated.or(() -> find(actor, id));
    }

    public int markAllRead(Identity actor) {
        return forActor("""
                WITH unread AS (
                    SELECT n.id FROM notification n WHERE n.read_at IS NULL AND
                """ + VISIBLE + """
                    ORDER BY n.id FOR UPDATE OF n
                )
                UPDATE notification n SET read_at = greatest(transaction_timestamp(), n.created_at)
                FROM unread WHERE n.id = unread.id
                """, actor).update();
    }

    private JdbcClient.StatementSpec forActor(String sql, Identity actor) {
        return jdbc.sql(sql).param("recipient", actor.userId()).param("role", actor.role().name());
    }

    private JdbcClient.StatementSpec filtered(String sql, Identity actor, Filters filter) {
        return forActor(sql, actor).param("read", filter.read())
                .param("priority", filter.priority() == null ? null : filter.priority().name())
                .param("type", filter.type() == null ? null : filter.type().name())
                .param("fromTime", ceilingMicroseconds(filter.from())).param("untilTime", ceilingMicroseconds(filter.until()));
    }

    private static OffsetDateTime ceilingMicroseconds(OffsetDateTime time) {
        if (time == null) {
            return null;
        }
        // PostgreSQL stores microseconds. This preserves both inclusive lower and exclusive upper bounds.
        int remainder = time.getNano() % 1_000;
        return remainder == 0 ? time : time.plusNanos(1_000 - remainder);
    }
}

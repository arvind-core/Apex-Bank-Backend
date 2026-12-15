package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.application.scheduled.ScheduledPaymentViews.Page;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentViews.View;
import com.apexbank.modules.account.domain.ScheduledPayment.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
public class ScheduledPaymentReadStore {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    private static final String VIEW = """
            SELECT id, status, source_account_id, source_upi_snapshot, receiver_upi_snapshot,
                   receiver_account_id, amount, remark, scheduled_at, execution_deadline, created_at
            """;

    private final JdbcClient jdbc;

    public Optional<View> findOwned(UUID customer, UUID id) {
        return jdbc.sql(VIEW + " FROM scheduled_payment WHERE source_customer_id = :customer AND id = :id")
                .param("customer", customer).param("id", id).query(ScheduledPaymentReadStore::view).optional();
    }

    public Page list(UUID customer, Status status, UUID source, LocalDate from, LocalDate to, int page, int size) {
        var where = new StringBuilder(" FROM scheduled_payment WHERE source_customer_id = :customer");
        var params = new MapSqlParameterSource("customer", customer);
        if (status != null) {
            where.append(" AND status = :status");
            params.addValue("status", status.name());
        }
        if (source != null) {
            where.append(" AND source_account_id = :source");
            params.addValue("source", source);
        }
        if (from != null) {
            where.append(" AND scheduled_at >= :from");
            params.addValue("from", from.atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
        }
        if (to != null) {
            where.append(" AND scheduled_at < :to");
            params.addValue("to", to.plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
        }
        long total = jdbc.sql("SELECT count(*)" + where).paramSource(params).query(Long.class).single();
        params.addValue("offset", (long) page * size).addValue("size", size);
        var items = jdbc.sql(VIEW + where + " ORDER BY scheduled_at, id LIMIT :size OFFSET :offset")
                .paramSource(params).query(ScheduledPaymentReadStore::view).list();
        return new Page(items, page, size, total, Math.ceilDiv(total, size));
    }

    /** Observes immutable routing keys without adding a schedule entity to the persistence context. */
    public Optional<Routing> observeDue(UUID id) {
        return jdbc.sql("""
                SELECT source_user_account_id, source_customer_id, source_account_id, receiver_account_id,
                       source_upi_identity, receiver_upi_identity
                FROM scheduled_payment WHERE id = :id AND status = 'SCHEDULED' AND scheduled_at <= statement_timestamp()
                """).param("id", id).query((row, index) -> new Routing(
                uuid(row, "source_user_account_id"), uuid(row, "source_customer_id"), uuid(row, "source_account_id"),
                uuid(row, "receiver_account_id"), uuid(row, "source_upi_identity"), uuid(row, "receiver_upi_identity")))
                .optional();
    }

    @Transactional(readOnly = true, timeout = 15)
    public List<UUID> findMissed(int limit) {
        configureExecutionTimeouts();
        return jdbc.sql("""
                SELECT id FROM scheduled_payment WHERE status = 'SCHEDULED' AND execution_deadline < statement_timestamp()
                ORDER BY execution_deadline, id LIMIT :limit
                """).param("limit", limit).query(UUID.class).list();
    }

    @Transactional(readOnly = true, timeout = 15)
    public List<UUID> findDue(int limit) {
        configureExecutionTimeouts();
        return jdbc.sql("""
                SELECT id FROM scheduled_payment WHERE status = 'SCHEDULED'
                    AND scheduled_at <= statement_timestamp() AND execution_deadline >= statement_timestamp()
                ORDER BY scheduled_at, id LIMIT :limit
                """).param("limit", limit).query(UUID.class).list();
    }

    @Transactional(readOnly = true, timeout = 15)
    public List<UUID> findRecoveryCandidates(boolean expired, int limit) {
        configureExecutionTimeouts();
        String expiry = expired ? "p.execution_deadline < statement_timestamp()"
                : "p.execution_deadline >= statement_timestamp()";
        String order = expired ? "p.execution_deadline" : "p.scheduled_at";
        return jdbc.sql("""
                SELECT p.id FROM scheduled_payment p
                LEFT JOIN scheduled_payment_sync s ON s.scheduled_payment_id = p.id
                WHERE p.status = 'SCHEDULED' AND p.scheduled_at <= statement_timestamp()
                  AND %s
                  AND (s.execution_retry_at IS NULL OR s.execution_retry_at <= statement_timestamp())
                ORDER BY COALESCE(s.execution_retry_at, %s), p.id LIMIT :limit
                """.formatted(expiry, order)).param("limit", limit).query(UUID.class).list();
    }

    public boolean matchesCustomerPhone(UUID customer, String phone) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM customer WHERE id = :id AND phone_number = :phone)")
                .param("id", customer).param("phone", phone).query(Boolean.class).single();
    }

    public void configureExecutionTimeouts() {
        jdbc.sql("SET LOCAL lock_timeout = '3s'").update();
        jdbc.sql("SET LOCAL statement_timeout = '10s'").update();
    }

    private static View view(ResultSet row, int index) throws SQLException {
        return new View(uuid(row, "id"), Status.valueOf(row.getString("status")), uuid(row, "source_account_id"),
                row.getString("source_upi_snapshot"), row.getString("receiver_upi_snapshot"),
                uuid(row, "receiver_account_id"), row.getBigDecimal("amount"), row.getString("remark"),
                instant(row, "scheduled_at"), instant(row, "execution_deadline"), instant(row, "created_at"));
    }

    private static UUID uuid(ResultSet row, String name) throws SQLException {
        return row.getObject(name, UUID.class);
    }

    private static Instant instant(ResultSet row, String name) throws SQLException {
        return row.getObject(name, OffsetDateTime.class).toInstant();
    }

    public record Routing(UUID user, UUID customer, UUID sourceAccount, UUID receiverAccount, UUID sourceUpi,
                          UUID receiverUpi) {}
}

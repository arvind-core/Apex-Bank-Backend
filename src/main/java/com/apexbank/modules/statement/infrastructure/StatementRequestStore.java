package com.apexbank.modules.statement.infrastructure;

import com.apexbank.modules.configuration.application.BankConfigurationService.StatementPolicy;
import com.apexbank.modules.statement.domain.StatementRequest.Criteria;
import com.apexbank.modules.statement.domain.StatementRequest.Failure;
import com.apexbank.modules.statement.domain.StatementRequest.Filters;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import com.apexbank.modules.statement.domain.StatementRequest.Metadata;
import com.apexbank.modules.statement.domain.StatementRequest.Page;
import com.apexbank.modules.statement.domain.StatementRequest.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class StatementRequestStore {
    private static final String FIELDS = "id, status, format, requested_at, ready_at, expires_at, failure_code";
    private final JdbcClient jdbc;

    public boolean ownsSelection(UUID customer, List<UUID> accounts) {
        return jdbc.sql("SELECT count(*) FROM account WHERE customer_id = :customer AND id = ANY(:accounts)")
                .param("customer", customer).param("accounts", uuidArray(accounts)).query(Long.class).single()
                == accounts.size();
    }

    public boolean pending(UUID customer) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM statement_request
                    WHERE customer_id = :customer AND status IN ('REQUESTED', 'PROCESSING'))
                """).param("customer", customer).query(Boolean.class).single();
    }

    public Optional<Instant> cooldown(UUID customer, Instant now) {
        return jdbc.sql("""
                SELECT expires_at FROM statement_request WHERE customer_id = :customer
                    AND status = 'READY' AND expires_at > :now ORDER BY expires_at DESC LIMIT 1
                """).param("customer", customer).param("now", utc(now))
                .query((row, index) -> instant(row, "expires_at")).optional();
    }

    public void insert(UUID id, UUID customer, Criteria criteria, Instant now, Instant slot, StatementPolicy policy) {
        jdbc.sql("""
                INSERT INTO statement_request (id, customer_id, format, direction, from_date, until_date, requested_at,
                    cutoff_at, scheduled_at, execution_deadline, generation_hour_ist, retention_days, configuration_version,
                    destination_revision, status, due_at)
                SELECT :id, c.id, :format, :direction, :fromDate, :untilDate, :now, :now, :slot,
                    :slot + interval '24 hours', :hour, :retention, :version, c.notification_email_revision, 'REQUESTED', :slot
                FROM customer c WHERE c.id = :customer
                """).param("id", id).param("customer", customer).param("format", criteria.format().name())
                .param("direction", criteria.direction().name()).param("fromDate", criteria.from())
                .param("untilDate", criteria.until()).param("now", utc(now)).param("slot", utc(slot))
                .param("hour", policy.generationHourIst()).param("retention", policy.retentionDays())
                .param("version", policy.version()).update();
        jdbc.sql("""
                INSERT INTO statement_request_account (statement_request_id, account_id, customer_id)
                SELECT :id, a.id, a.customer_id FROM account a WHERE a.customer_id = :customer AND a.id = ANY(:accounts)
                """).param("id", id).param("customer", customer).param("accounts", uuidArray(criteria.accountIds())).update();
    }

    public Optional<Metadata> find(UUID customer, UUID id, Instant now) {
        return jdbc.sql("SELECT " + FIELDS + """
                 FROM statement_request WHERE customer_id = :customer AND id = :id
                    AND (purge_after IS NULL OR purge_after > :now)
                """).param("customer", customer).param("id", id).param("now", utc(now))
                .query(StatementRequestStore::metadata).optional();
    }

    public Page list(UUID customer, Filters filters, Instant now) {
        var values = new MapSqlParameterSource("customer", customer).addValue("now", utc(now));
        var where = new StringBuilder("""
                 FROM statement_request WHERE customer_id = :customer AND (purge_after IS NULL OR purge_after > :now)
                """);
        if (filters.status() != null) {
            where.append(" AND status = :status");
            values.addValue("status", filters.status().name());
        }
        if (filters.format() != null) {
            where.append(" AND format = :format");
            values.addValue("format", filters.format().name());
        }
        if (filters.from() != null) {
            where.append(" AND requested_at >= :from");
            values.addValue("from", filterTime(filters.from()));
        }
        if (filters.until() != null) {
            where.append(" AND requested_at < :until");
            values.addValue("until", filterTime(filters.until()));
        }
        long count = jdbc.sql("SELECT count(*)" + where).paramSource(values).query(Long.class).single();
        int offset = filters.page() * filters.pageSize();
        var items = List.<Metadata>of();
        if (offset < count) {
            String order = filters.oldestFirst() ? " ASC" : " DESC";
            items = jdbc.sql("SELECT " + FIELDS + where + " ORDER BY requested_at" + order + ", id" + order
                            + " LIMIT :limit OFFSET :offset")
                    .paramSource(values.addValue("limit", filters.pageSize()).addValue("offset", offset))
                    .query(StatementRequestStore::metadata).list();
        }
        return new Page(List.copyOf(items), filters.page(), filters.pageSize(), count, Math.ceilDiv(count, filters.pageSize()));
    }

    private static Metadata metadata(ResultSet row, int index) throws SQLException {
        String failure = row.getString("failure_code");
        return new Metadata(row.getObject("id", UUID.class), Status.valueOf(row.getString("status")),
                Format.valueOf(row.getString("format")), instant(row, "requested_at"), instant(row, "ready_at"),
                instant(row, "expires_at"), failure == null ? null : Failure.valueOf(failure));
    }

    static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static OffsetDateTime utc(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    // PostgreSQL stores microseconds. Round both half-open bounds up to preserve comparisons.
    private static OffsetDateTime filterTime(Instant bound) {
        Instant floor = bound.truncatedTo(ChronoUnit.MICROS);
        return utc(bound.equals(floor) ? floor : floor.plus(1, ChronoUnit.MICROS));
    }

    private static SqlArrayValue uuidArray(List<UUID> ids) {
        return new SqlArrayValue("uuid", ids.toArray());
    }
}

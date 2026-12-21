package com.apexbank.modules.statement.infrastructure;

import static com.apexbank.modules.statement.infrastructure.StatementRequestStore.instant;
import static com.apexbank.modules.statement.infrastructure.StatementRequestStore.utc;

import com.apexbank.modules.statement.domain.StatementReport;
import com.apexbank.modules.statement.domain.StatementReport.Row;
import com.apexbank.modules.statement.domain.StatementRequest;
import com.apexbank.modules.statement.domain.StatementRequest.Direction;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore.Lease;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY, readOnly = true)
public class StatementProjection {
    private static final String EFFECTS = """
            WITH selected AS (
                SELECT a.id, right(a.account_number, 4) AS last_four, row_number() OVER (ORDER BY a.id) AS ordinal
                FROM statement_request r JOIN statement_request_account s
                    ON (s.statement_request_id, s.customer_id) = (r.id, r.customer_id)
                JOIN account a ON (a.id, a.customer_id) = (s.account_id, r.customer_id)
                WHERE r.id = ?
            )
            SELECT s.last_four, s.ordinal, f.transaction_at, f.transaction_reference, f.transaction_type,
                e.direction, e.amount, e.previous_balance, e.resulting_balance
            FROM selected s JOIN transaction_account_effect e ON e.account_id = s.id
            JOIN financial_transaction f ON f.id = e.financial_transaction_id
            WHERE f.status = 'SUCCESS' AND f.transaction_at >= ? AND f.transaction_at < ? AND f.transaction_at <= ?
                AND (? = 'ALL' OR e.direction = CASE WHEN ? = 'INCOMING' THEN 'CREDIT' ELSE 'DEBIT' END)
            ORDER BY f.transaction_at, f.id, s.id
            LIMIT ?
            """;

    private final JdbcClient jdbc;
    private final JdbcTemplate streamJdbc;

    public Optional<StatementReport> report(Lease lease, Instant now) {
        return jdbc.sql("""
                SELECT r.id, r.format, r.from_date, r.until_date, r.cutoff_at, r.direction,
                    (SELECT count(*) FROM statement_request_account s WHERE s.statement_request_id = r.id) AS accounts
                FROM statement_request r WHERE r.id = :id AND r.status = 'PROCESSING' AND r.email_state = 'WAITING'
                    AND r.artifact_id IS NULL AND r.lease_token = :token AND r.lease_until > :now
                """).param("id", lease.id()).param("token", lease.token()).param("now", utc(now))
                .query((row, index) -> new StatementReport(row.getObject("id", UUID.class),
                        Format.valueOf(row.getString("format")), row.getObject("from_date", LocalDate.class),
                        row.getObject("until_date", LocalDate.class), instant(row, "cutoff_at"),
                        Direction.valueOf(row.getString("direction")), row.getInt("accounts"))).optional();
    }

    public void stream(StatementReport report, Consumer<Row> consumer) {
        var zone = StatementRequest.BUSINESS_ZONE;
        streamJdbc.query(connection -> {
            var statement = connection.prepareStatement(EFFECTS);
            statement.setFetchSize(128);
            statement.setObject(1, report.requestId());
            statement.setObject(2, report.from().atStartOfDay(zone).toOffsetDateTime());
            statement.setObject(3, report.until().atStartOfDay(zone).toOffsetDateTime());
            statement.setObject(4, utc(report.cutoff()));
            statement.setString(5, report.direction().name());
            statement.setString(6, report.direction().name());
            statement.setInt(7, StatementReport.MAX_EFFECTS + 1);
            return statement;
        }, (RowCallbackHandler) row -> consumer.accept(new Row(
                "A" + row.getLong("ordinal") + " ****" + row.getString("last_four"), instant(row, "transaction_at"),
                row.getString("transaction_reference"), row.getString("transaction_type"), row.getString("direction"),
                row.getBigDecimal("amount"), row.getBigDecimal("previous_balance"), row.getBigDecimal("resulting_balance"))));
    }
}

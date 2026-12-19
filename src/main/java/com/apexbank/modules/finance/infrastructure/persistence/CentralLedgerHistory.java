package com.apexbank.modules.finance.infrastructure.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CentralLedgerHistory {
    private static final String HISTORY = """
            FROM financial_transaction f
            JOIN central_ledger_movement m ON m.financial_transaction_id = f.id
            WHERE f.status = 'SUCCESS'
                AND f.transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
                    'CREDIT_CARD_CREDIT_SETTLEMENT', 'BRANCH_FUNDING_APPROVAL', 'BRANCH_FUNDS_RETURN')
            """;

    private final JdbcClient jdbc;

    CentralLedgerHistory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Injection> findInjection(UUID eventId) {
        return jdbc.sql("""
                SELECT f.transaction_reference, f.amount, m.resulting_balance, f.transaction_at
                FROM central_ledger_movement m
                JOIN financial_transaction f ON f.id = m.financial_transaction_id
                WHERE f.id = :id AND f.status = 'SUCCESS' AND f.transaction_type = 'CENTRAL_FUND_INJECTION'
                """).param("id", eventId).query((row, index) -> new Injection(row.getString("transaction_reference"),
                row.getBigDecimal("amount"), row.getBigDecimal("resulting_balance"),
                row.getObject("transaction_at", OffsetDateTime.class).toInstant())).optional();
    }

    public MovementPage findMovements(Instant start, Instant end, String type, boolean ascending, long offset, int limit) {
        StringBuilder filter = new StringBuilder(HISTORY);
        var parameters = new MapSqlParameterSource();
        if (type != null) {
            filter.append(" AND f.transaction_type = :type");
            parameters.addValue("type", type);
        }
        if (start != null) {
            filter.append(" AND f.transaction_at >= :start");
            parameters.addValue("start", start.atOffset(ZoneOffset.UTC));
        }
        if (end != null) {
            filter.append(" AND f.transaction_at < :end");
            parameters.addValue("end", end.atOffset(ZoneOffset.UTC));
        }
        long total = jdbc.sql("SELECT count(*) " + filter).paramSource(parameters).query(Long.class).single();
        if (offset >= total) {
            return new MovementPage(List.of(), total);
        }
        parameters.addValue("offset", offset).addValue("limit", limit);
        String order = ascending ? " ORDER BY f.transaction_at ASC, f.id ASC"
                : " ORDER BY f.transaction_at DESC, f.id DESC";
        var items = jdbc.sql("""
                SELECT f.transaction_reference, f.transaction_type, f.amount, m.previous_balance,
                       m.resulting_balance, f.remark, f.transaction_at
                """ + filter + order + " LIMIT :limit OFFSET :offset")
                .paramSource(parameters).query((row, index) -> new Movement(row.getString("transaction_reference"),
                        row.getString("transaction_type"), row.getBigDecimal("amount"),
                        row.getBigDecimal("previous_balance"), row.getBigDecimal("resulting_balance"),
                        row.getString("remark"), row.getObject("transaction_at", OffsetDateTime.class).toInstant()))
                .list();
        return new MovementPage(items, total);
    }

    public record MovementPage(List<Movement> items, long total) {
    }

    public record Movement(String transactionReference, String movementType, BigDecimal amount,
                           BigDecimal previousBalance, BigDecimal resultingBalance, String reason, Instant transactionAt) {
    }

    public record Injection(String transactionReference, BigDecimal amount, BigDecimal resultingBalance,
                            Instant transactionAt) {
    }
}

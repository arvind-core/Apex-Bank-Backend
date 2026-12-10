package com.apexbank.modules.finance.infrastructure.persistence;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CentralLedgerHistory {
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

    public record Injection(String transactionReference, BigDecimal amount, BigDecimal resultingBalance,
                            Instant transactionAt) {
    }
}

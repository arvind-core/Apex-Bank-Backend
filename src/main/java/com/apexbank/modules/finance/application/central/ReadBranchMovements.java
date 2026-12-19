package com.apexbank.modules.finance.application.central;

import com.apexbank.shared.config.ApexBankProperties;
import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ReadBranchMovements {
    private static final String FILTERS = """
            FROM branch_financial_movement m JOIN financial_transaction f ON f.id = m.financial_transaction_id
            WHERE m.branch_id = :branch AND f.status = 'SUCCESS'
              AND (CAST(:type AS varchar) IS NULL OR f.transaction_type = :type)
              AND (CAST(:start AS timestamptz) IS NULL OR f.transaction_at >= :start)
              AND (CAST(:end AS timestamptz) IS NULL OR f.transaction_at < :end)
            """;

    private final JdbcClient jdbc;
    private final ApexBankProperties properties;

    @Transactional(readOnly = true, propagation = Propagation.MANDATORY)
    public Page list(UUID branch, Query query) {
        var zone = properties.businessTimeZone();
        var start = query.from() == null ? null : query.from().atStartOfDay(zone).toOffsetDateTime();
        var end = query.until() == null ? null : query.until().plusDays(1).atStartOfDay(zone).toOffsetDateTime();
        String type = query.movementType() == null ? null : query.movementType().name();
        long total = bind("SELECT count(*) " + FILTERS, branch, type, start, end).query(Long.class).single();
        String order = query.ascending() ? " ORDER BY f.transaction_at ASC, m.id ASC" : " ORDER BY f.transaction_at DESC, m.id DESC";
        var items = bind("""
                SELECT f.transaction_reference, f.transaction_type, m.position_type, m.direction,
                       m.amount, m.previous_position, m.resulting_position, f.transaction_at
                """ + FILTERS + order + " LIMIT :limit OFFSET :offset", branch, type, start, end)
                .param("limit", query.pageSize()).param("offset", (long) query.page() * query.pageSize())
                .query((row, index) -> new Movement(row.getString("transaction_reference"), row.getString("transaction_type"),
                        row.getString("position_type"), row.getString("direction"), row.getBigDecimal("amount"),
                        row.getBigDecimal("previous_position"), row.getBigDecimal("resulting_position"),
                        row.getObject("transaction_at", OffsetDateTime.class).toInstant())).list();
        return new Page(items, query.page(), query.pageSize(), total, total == 0 ? 0 : (total - 1) / query.pageSize() + 1);
    }

    private JdbcClient.StatementSpec bind(String sql, UUID branch, String type, OffsetDateTime start, OffsetDateTime end) {
        return jdbc.sql(sql).param("branch", branch).param("type", type).param("start", start).param("end", end);
    }

    public enum Type {
        BRANCH_INITIAL_FUNDING, BRANCH_FUNDING_APPROVAL, BRANCH_FUNDS_RETURN, BRANCH_DEPOSIT_CONSOLIDATION, ACCOUNT_INITIAL_FUNDING, ACCOUNT_TRANSFER,
        DEBIT_CARD_PURCHASE, CREDIT_CARD_PAYMENT, CREDIT_CARD_CREDIT_SETTLEMENT, ACCOUNT_BRANCH_RELOCATION,
        LOAN_DISBURSEMENT, LOAN_PAYMENT
    }

    public record Query(int page, int pageSize, Type movementType, LocalDate from, LocalDate until, boolean ascending) {
        public Query {
            if (page < 0 || page > 1_000 || pageSize < 1 || pageSize > 100
                    || from != null && (from.getYear() < 1 || from.getYear() > 9999)
                    || until != null && (until.getYear() < 1 || until.getYear() > 9999)
                    || from != null && until != null && from.isAfter(until)) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid branch movement filters.");
            }
        }
    }

    public record Movement(String transactionReference, String movementType, String positionType, String direction,
                           BigDecimal amount, BigDecimal previousPosition, BigDecimal resultingPosition,
                           Instant transactionAt) {}
    public record Page(List<Movement> items, int page, int pageSize, long totalElements, long totalPages) {}
}

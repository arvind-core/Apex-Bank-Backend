package com.apexbank.modules.finance.application.history;

import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, propagation = Propagation.MANDATORY)
public class CreditCardPurchaseHistory {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    private final JdbcClient jdbc;

    public Page list(UUID card, Query query) {
        var where = new StringBuilder("""
                FROM financial_transaction f
                WHERE f.transaction_type = 'CREDIT_CARD_PURCHASE' AND f.credit_card_id = :card
                """);
        var parameters = new MapSqlParameterSource("card", card);
        if (query.from() != null) {
            where.append(" AND f.transaction_at >= :fromTime");
            parameters.addValue("fromTime", query.from().atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
        }
        if (query.to() != null) {
            where.append(" AND f.transaction_at < :untilTime");
            parameters.addValue("untilTime", query.to().plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
        }
        if (query.category() != null) {
            where.append(" AND f.merchant_category = :category");
            parameters.addValue("category", query.category());
        }
        if (query.status() != null) {
            where.append(" AND f.status = :status");
            parameters.addValue("status", query.status().name());
        }
        long count = jdbc.sql("SELECT count(*) " + where).paramSource(parameters).query(Long.class).single();
        parameters.addValue("limit", query.pageSize()).addValue("offset", (long) query.page() * query.pageSize());
        var items = jdbc.sql("""
                SELECT f.transaction_reference, f.status, f.amount, f.fee_amount, f.applied_fee_rate,
                       f.credit_balance_applied_amount, f.credit_card_billing_cycle_id, f.failure_reason,
                       f.merchant_category, f.is_international, f.online_purchase, f.transaction_at,
                       (SELECT p.display_snapshot FROM transaction_party p WHERE p.financial_transaction_id = f.id
                          AND p.party_type = 'EXTERNAL_MERCHANT' AND p.party_reference = 'SIMULATED') AS merchant
                """ + where + " ORDER BY f.transaction_at DESC, f.id DESC LIMIT :limit OFFSET :offset")
                .paramSource(parameters).query((row, index) -> new Details(row.getString("transaction_reference"),
                        row.getString("status"), row.getBigDecimal("amount"), row.getBigDecimal("fee_amount"),
                        row.getBigDecimal("applied_fee_rate"), row.getBigDecimal("credit_balance_applied_amount"),
                        row.getObject("credit_card_billing_cycle_id", UUID.class), row.getString("merchant"),
                        row.getString("merchant_category"), row.getBoolean("is_international"), row.getBoolean("online_purchase"),
                        row.getString("failure_reason"), row.getObject("transaction_at", OffsetDateTime.class).toInstant())).list();
        return new Page(items, query.page(), query.pageSize(), count, (count + query.pageSize() - 1) / query.pageSize());
    }

    public record Query(LocalDate from, LocalDate to, String category, TransactionHistory.State status, int page, int pageSize) {
        public Query {
            if (page < 0 || pageSize < 1 || pageSize > 100 || from != null && to != null && from.isAfter(to)
                    || category != null && !category.matches("[A-Z][A-Z0-9_]{0,39}")) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid credit card history filters.");
            }
        }
    }

    public record Page(List<Details> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record Details(String transactionReference, String status, BigDecimal amount, BigDecimal feeAmount,
                          BigDecimal appliedFeeRate, BigDecimal creditBalanceAppliedAmount, UUID billingCycleId,
                          String merchantName, String merchantCategory, boolean isInternational, boolean onlinePurchase,
                          String failureCode, Instant transactionAt) {}
}

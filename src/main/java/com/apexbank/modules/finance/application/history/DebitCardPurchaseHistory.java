package com.apexbank.modules.finance.application.history;

import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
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
public class DebitCardPurchaseHistory {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    private static final String CARD_PURCHASES = """
            FROM financial_transaction f
            WHERE f.transaction_type = 'DEBIT_CARD_PURCHASE' AND f.status = 'SUCCESS' AND f.debit_card_id = :card
            """;
    private final JdbcClient jdbc;

    public MonthlyUsage monthlyUsage(UUID account, Instant at) {
        var month = YearMonth.from(at.atZone(BUSINESS_ZONE));
        var from = month.atDay(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime();
        var until = month.plusMonths(1).atDay(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime();
        return jdbc.sql("""
                SELECT coalesce(sum(amount) FILTER (WHERE NOT is_international), 0.00) AS domestic,
                       coalesce(sum(amount) FILTER (WHERE is_international), 0.00) AS international
                  FROM financial_transaction
                 WHERE transaction_type = 'DEBIT_CARD_PURCHASE' AND status = 'SUCCESS'
                   AND purchase_account_id = :account AND transaction_at >= :fromTime AND transaction_at < :untilTime
                """).param("account", account).param("fromTime", from).param("untilTime", until)
                .query((row, index) -> new MonthlyUsage(month, row.getBigDecimal("domestic"),
                        row.getBigDecimal("international"))).single();
    }

    public Page list(UUID card, Query query) {
        if (query.direction() == TransactionHistory.Direction.INCOMING || query.status() == TransactionHistory.State.FAILED) {
            return new Page(List.of(), query.page(), query.pageSize(), 0, 0);
        }
        var where = new StringBuilder(CARD_PURCHASES);
        var params = new MapSqlParameterSource("card", card);
        if (query.from() != null) {
            where.append(" AND f.transaction_at >= :fromTime");
            params.addValue("fromTime", query.from().atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
        }
        if (query.to() != null) {
            where.append(" AND f.transaction_at < :untilTime");
            params.addValue("untilTime", query.to().plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
        }
        long count = jdbc.sql("SELECT count(*) " + where).paramSource(params).query(Long.class).single();
        params.addValue("limit", query.pageSize()).addValue("offset", (long) query.page() * query.pageSize());
        var items = jdbc.sql("""
                SELECT f.transaction_reference, f.status, f.amount, f.fee_amount, f.applied_fee_rate,
                       f.merchant_category, f.is_international, f.online_purchase, f.transaction_at,
                       (SELECT p.display_snapshot FROM transaction_party p WHERE p.financial_transaction_id = f.id
                          AND p.party_type = 'EXTERNAL_MERCHANT' AND p.party_reference = 'SIMULATED') AS merchant
                """ + where + " ORDER BY f.transaction_at DESC, f.id DESC LIMIT :limit OFFSET :offset")
                .paramSource(params).query((row, index) -> {
                    var amount = row.getBigDecimal("amount");
                    var fee = row.getBigDecimal("fee_amount");
                    return new Details(row.getString("transaction_reference"), row.getString("status"), "OUTGOING",
                            amount, fee, row.getBigDecimal("applied_fee_rate"), amount.add(fee), row.getString("merchant"),
                            row.getString("merchant_category"), row.getBoolean("is_international"),
                            row.getBoolean("online_purchase"), row.getObject("transaction_at", OffsetDateTime.class).toInstant());
                }).list();
        return new Page(items, query.page(), query.pageSize(), count, (count + query.pageSize() - 1) / query.pageSize());
    }

    public record Query(LocalDate from, LocalDate to, TransactionHistory.Direction direction, TransactionHistory.State status,
                        int page, int pageSize) {
        public Query {
            if (page < 0 || pageSize < 1 || pageSize > 100 || (from != null && to != null && from.isAfter(to))) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid debit card history filters.");
            }
        }
    }

    public record Page(List<Details> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record Details(String transactionReference, String status, String direction, BigDecimal amount, BigDecimal feeAmount,
                          BigDecimal appliedFeeRate, BigDecimal totalDebit, String merchantName, String merchantCategory,
                          boolean isInternational, boolean onlinePurchase, Instant transactionAt) {}

    public record MonthlyUsage(YearMonth month, BigDecimal domestic, BigDecimal international) {
        public BigDecimal forPurchase(boolean overseas) {
            return overseas ? international : domestic;
        }
    }
}

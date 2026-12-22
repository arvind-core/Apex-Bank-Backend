package com.apexbank.modules.finance.application.history;

import com.apexbank.shared.exception.ApexBankException;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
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
public class TransactionHistory {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");
    private static final String SOURCES = """
            FROM financial_transaction f
            LEFT JOIN transaction_party s ON s.financial_transaction_id = f.id AND s.transfer_role = 'SOURCE'
            LEFT JOIN transaction_party d ON d.financial_transaction_id = f.id AND d.transfer_role = 'DESTINATION'
            LEFT JOIN account_opening_funding o ON o.financial_transaction_id = f.id
            LEFT JOIN loan_payment repayment ON repayment.financial_transaction_id = f.id
            LEFT JOIN account purchase_account ON purchase_account.id = coalesce(f.purchase_account_id,
                f.credit_card_payment_source_id, repayment.source_account_id)
            LEFT JOIN loan_origination loan ON loan.financial_transaction_id = f.id
            LEFT JOIN account settlement_account ON settlement_account.id = coalesce(f.credit_card_settlement_account_id, loan.destination_account_id)
            """;
    private static final String OWNED = """
            WHERE (s.customer_id = :customer OR (d.customer_id = :customer AND f.status = 'SUCCESS')
                OR o.customer_id = :customer OR purchase_account.customer_id = :customer OR settlement_account.customer_id = :customer)
            """;
    private static final String FROM = SOURCES + """
            LEFT JOIN transaction_party purchase_source ON purchase_source.financial_transaction_id = f.id
                AND purchase_source.party_type = 'ACCOUNT' AND purchase_source.party_reference = purchase_account.id::text
            LEFT JOIN transaction_party settlement_destination ON settlement_destination.financial_transaction_id = f.id
                AND settlement_destination.party_type = 'ACCOUNT' AND settlement_destination.party_reference = settlement_account.id::text
            LEFT JOIN transaction_party created ON created.financial_transaction_id = f.id
                AND created.party_type = 'ACCOUNT' AND created.party_reference = o.account_id::text
            """ + OWNED;
    private static final String RECENT_FIRST = " ORDER BY f.transaction_at DESC, f.id DESC";
    private static final String SELECT = """
            SELECT f.id, f.transaction_reference, f.transaction_type, f.status, f.payment_method, f.amount,
                   f.fee_amount, f.transaction_at, f.remark, f.failure_reason, coalesce(loan.loan_id, repayment.loan_id) AS loan_id,
                   coalesce(s.account_id, purchase_account.id) AS source_id,
                   coalesce(s.customer_id, purchase_account.customer_id) AS source_owner,
                   coalesce(s.display_snapshot, purchase_source.display_snapshot) AS source_number,
                   s.account_ifsc_snapshot AS source_ifsc, s.account_holder_snapshot AS source_name,
                   coalesce(d.account_id, o.account_id, settlement_account.id) AS destination_id,
                   coalesce(d.customer_id, o.customer_id, settlement_account.customer_id) AS destination_owner,
                   coalesce(d.display_snapshot, created.display_snapshot, settlement_destination.display_snapshot) AS destination_number,
                   d.account_ifsc_snapshot AS destination_ifsc, d.account_holder_snapshot AS destination_name
            """;
    private final JdbcClient jdbc;

    /** Compact, customer-wide preview of the same events used by transaction history. */
    public List<Activity> recent(UUID customer) {
        return jdbc.sql("""
                SELECT f.transaction_reference, f.transaction_type, f.status, f.amount, f.transaction_at
                """ + SOURCES + OWNED + RECENT_FIRST + " LIMIT 5")
                .param("customer", customer)
                .query((row, index) -> {
                    var reference = row.getString("transaction_reference");
                    return new Activity(reference, row.getString("transaction_type"), row.getString("status"),
                            row.getBigDecimal("amount"), row.getObject("transaction_at", OffsetDateTime.class).toInstant(),
                            "/api/v1/transactions/" + reference);
                }).list();
    }

    public Page list(UUID customer, Query query) {
        var params = new MapSqlParameterSource("customer", customer);
        StringBuilder from = new StringBuilder(FROM);
        if (query.accountId() != null) {
            params.addValue("account", query.accountId());
        }
        String outgoing = "(coalesce(s.customer_id, purchase_account.customer_id) = :customer"
                + (query.accountId() == null ? ")" : " AND coalesce(s.account_id, purchase_account.id) = :account)");
        String incoming = "((d.customer_id = :customer AND f.status = 'SUCCESS'"
                + (query.accountId() == null ? ")" : " AND d.account_id = :account)")
                + " OR (coalesce(o.customer_id, settlement_account.customer_id) = :customer"
                + (query.accountId() == null ? "))" : " AND coalesce(o.account_id, settlement_account.id) = :account))");
        if (query.direction() == Direction.OUTGOING) {
            from.append(" AND ").append(outgoing);
        } else if (query.direction() == Direction.INCOMING) {
            from.append(" AND ").append(incoming);
        } else if (query.accountId() != null) {
            from.append(" AND (").append(outgoing).append(" OR ").append(incoming).append(")");
        }
        if (query.method() != null) {
            params.addValue("method", query.method().name());
            from.append(" AND f.payment_method = :method");
        }
        if (query.type() != null) {
            params.addValue("type", query.type().name());
            from.append(" AND f.transaction_type = :type");
        }
        if (query.status() != null) {
            params.addValue("status", query.status().name());
            from.append(" AND f.status = :status");
        }
        if (query.from() != null) {
            params.addValue("from", query.from().atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
            from.append(" AND f.transaction_at >= :from");
        }
        if (query.to() != null) {
            params.addValue("until", query.to().plusDays(1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime());
            from.append(" AND f.transaction_at < :until");
        }
        long total = jdbc.sql("SELECT count(*) " + from).paramSource(params).query(Long.class).single();
        params.addValue("limit", query.pageSize()).addValue("offset", (long) query.page() * query.pageSize());
        var rows = jdbc.sql(SELECT + from + RECENT_FIRST + " LIMIT :limit OFFSET :offset")
                .paramSource(params).query((row, i) -> stored(row, customer)).list();
        return new Page(withEffects(rows, customer, query.accountId()), query.page(), query.pageSize(), total,
                (total + query.pageSize() - 1) / query.pageSize());
    }

    public Details get(UUID customer, String reference) {
        var result = jdbc.sql(SELECT + FROM + " AND f.transaction_reference = :reference")
                .param("customer", customer).param("reference", reference)
                .query((row, i) -> stored(row, customer)).optional().orElseThrow(() ->
                        new ApexBankException("TRANSACTION_NOT_FOUND", HttpStatus.NOT_FOUND, "Transaction not found."));
        return withEffects(List.of(result), customer, null).getFirst();
    }

    private List<Details> withEffects(List<Stored> rows, UUID customer, UUID scopedAccount) {
        if (rows.isEmpty()) {
            return List.of();
        }
        var parameters = new MapSqlParameterSource("ids", rows.stream().map(Stored::id).toList())
                .addValue("customer", customer);
        String scope = scopedAccount == null ? "" : " AND e.account_id = :account";
        if (scopedAccount != null) {
            parameters.addValue("account", scopedAccount);
        }
        Map<UUID, List<Effect>> effects = jdbc.sql("""
                SELECT e.financial_transaction_id, e.account_id, e.direction, e.amount, e.previous_balance, e.resulting_balance
                FROM transaction_account_effect e JOIN account a ON a.id = e.account_id
                WHERE e.financial_transaction_id IN (:ids) AND a.customer_id = :customer
                """ + scope + " ORDER BY e.direction DESC, e.account_id").paramSource(parameters)
                .query((row, i) -> new StoredEffect(row.getObject("financial_transaction_id", UUID.class),
                        new Effect(row.getObject("account_id", UUID.class), row.getString("direction"),
                                row.getBigDecimal("amount"), row.getBigDecimal("previous_balance"),
                                row.getBigDecimal("resulting_balance")))).list().stream()
                .collect(Collectors.groupingBy(StoredEffect::eventId, LinkedHashMap::new,
                        Collectors.mapping(StoredEffect::effect, Collectors.toList())));
        return rows.stream().map(row -> row.details(effects.getOrDefault(row.id(), List.of()))).toList();
    }

    private static Stored stored(ResultSet row, UUID customer) throws SQLException {
        return new Stored(row.getObject("id", UUID.class), row.getString("transaction_reference"),
                row.getString("transaction_type"), row.getString("status"), row.getString("payment_method"),
                row.getBigDecimal("amount"), row.getBigDecimal("fee_amount"),
                row.getObject("transaction_at", OffsetDateTime.class).toInstant(),
                row.getString("remark"), row.getString("failure_reason"), row.getObject("loan_id", UUID.class),
                participant(row, "source", customer), participant(row, "destination", customer));
    }

    private static Participant participant(ResultSet row, String side, UUID customer) throws SQLException {
        UUID id = row.getObject(side + "_id", UUID.class);
        if (id == null) {
            return null;
        }
        UUID ownId = customer.equals(row.getObject(side + "_owner", UUID.class)) ? id : null;
        if (ownId == null && "UPI".equals(row.getString("payment_method"))) {
            return new Participant(null, null, null, row.getString(side + "_name"));
        }
        return new Participant(ownId, row.getString(side + "_number"),
                row.getString(side + "_ifsc"), row.getString(side + "_name"));
    }

    public enum Direction { OUTGOING, INCOMING }
    public enum Kind {
        ACCOUNT_INITIAL_FUNDING, ACCOUNT_TRANSFER, DEBIT_CARD_PURCHASE, CREDIT_CARD_PAYMENT,
        CREDIT_CARD_CREDIT_SETTLEMENT, LOAN_DISBURSEMENT, LOAN_PAYMENT
    }
    public enum Method {
        ACCOUNT_IFSC, OWN_ACCOUNT, UPI, DEBIT_CARD, CREDIT_CARD_MANUAL_PAYMENT, CREDIT_CARD_AUTOMATIC_PAYMENT,
        LOAN_EMI_DUE, LOAN_EMI_ADVANCE, LOAN_EMI_AUTOMATIC, LOAN_EARLY_CLOSURE
    }
    public enum State { SUCCESS, FAILED }

    public record Query(UUID accountId, Direction direction, Method method, Kind type, State status,
                        LocalDate from, LocalDate to, int page, int pageSize) {
        public Query {
            if (page < 0 || pageSize < 1 || pageSize > 100 || (from != null && to != null && from.isAfter(to))) {
                throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid transaction history filters.");
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Participant(UUID accountId, String accountNumber, String ifsc, String accountHolderName) {}
    public record Effect(UUID accountId, String direction, BigDecimal amount, @JsonIgnore BigDecimal previousBalance,
                         @JsonIgnore BigDecimal resultingBalance) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Details(String transactionReference, String transactionType, String status, String transferMethod,
                          BigDecimal amount, BigDecimal fees, Instant transactionAt, String remark, String failureReason,
                          UUID loanId, Participant sourceAccount, Participant destination, List<Effect> accountEffects) {}
    public record Page(List<Details> items, int page, int pageSize, long totalElements, long totalPages) {}
    public record Activity(String transactionReference, String transactionType, String status, BigDecimal amount,
                           Instant transactionAt, String detailPath) {}

    private record StoredEffect(UUID eventId, Effect effect) {}
    private record Stored(UUID id, String reference, String type, String status, String method, BigDecimal amount,
                          BigDecimal fees, Instant time, String remark, String failure, UUID loanId, Participant source, Participant destination) {
        Details details(List<Effect> effects) {
            return new Details(reference, type, status, method, amount, fees, time, remark, failure, loanId, source, destination, effects);
        }
    }
}

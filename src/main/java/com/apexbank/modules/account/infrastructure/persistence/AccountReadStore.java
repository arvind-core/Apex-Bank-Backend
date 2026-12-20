package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.application.query.AccountListQuery;
import com.apexbank.modules.account.application.query.AccountViews.Recipient;
import com.apexbank.modules.account.application.query.AccountViews.Branch;
import com.apexbank.modules.account.application.query.AccountViews.Details;
import com.apexbank.modules.account.application.query.AccountViews.Page;
import com.apexbank.modules.account.application.query.AccountViews.Summary;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.domain.AccountType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class AccountReadStore {
    private static final String SUMMARY = """
            SELECT a.id, a.account_number, a.account_type, a.status, a.balance, a.branch_id,
                b.branch_code, b.ifsc, b.name AS branch_name, (u.id IS NOT NULL) AS primary_for_default_upi
            """;
    private static final String OWNED_ACCOUNTS = """
            FROM account a
            JOIN branch b ON b.id = a.branch_id
            LEFT JOIN upi u ON u.customer_id = a.customer_id AND u.type = 'DEFAULT_PHONE'
                AND u.status = 'ACTIVE' AND u.account_id = a.id
            WHERE a.customer_id = :customer
            """;

    private static final String ELIGIBLE_RECIPIENT =
            " AND (a.status = 'ACTIVE' OR a.status = 'SUSPENDED' AND a.suspended_until <= clock_timestamp())";

    private final JdbcClient jdbc;

    public Optional<UUID> locateByAccountNumber(String number, String ifsc) {
        return jdbc.sql("""
                SELECT a.id FROM account a JOIN branch b ON b.id = a.branch_id
                WHERE a.account_number = :number AND b.ifsc = :ifsc
                """).param("number", number).param("ifsc", ifsc).query(UUID.class).optional();
    }

    public Optional<Recipient> verifyRecipient(String number, String ifsc) {
        return jdbc.sql("""
                SELECT a.account_number, b.ifsc, c.full_name FROM account a
                JOIN branch b ON b.id = a.branch_id JOIN customer c ON c.id = a.customer_id
                WHERE a.account_number = :number AND b.ifsc = :ifsc
                """ + ELIGIBLE_RECIPIENT).param("number", number).param("ifsc", ifsc)
                .query(AccountReadStore::recipient).optional();
    }

    public Optional<String> eligibleRecipientName(UUID accountId) {
        return jdbc.sql("""
                SELECT c.full_name FROM account a JOIN customer c ON c.id = a.customer_id WHERE a.id = :account
                """ + ELIGIBLE_RECIPIENT).param("account", accountId).query(String.class).optional();
    }

    public Optional<PhoneRecipient> eligiblePhoneRecipient(UUID accountId, UUID upiId) {
        return jdbc.sql("""
                SELECT c.id AS customer, c.full_name, c.profile_photo_revision, u.updated_at AS mapped_at
                FROM account a JOIN customer c ON c.id = a.customer_id
                JOIN upi u ON u.account_id = a.id AND u.customer_id = c.id
                WHERE a.id = :account AND u.id = :upi AND u.type = 'DEFAULT_PHONE' AND u.status = 'ACTIVE'
                """ + ELIGIBLE_RECIPIENT).param("account", accountId).param("upi", upiId)
                .query((row, index) -> new PhoneRecipient(row.getObject("customer", UUID.class),
                        row.getString("full_name"), row.getObject("profile_photo_revision", UUID.class),
                        row.getObject("mapped_at", java.time.OffsetDateTime.class).toInstant())).optional();
    }

    public record PhoneRecipient(UUID customer, String name, UUID revision, java.time.Instant mappedAt) {
        @Override
        public String toString() {
            return "PhoneRecipient[REDACTED]";
        }
    }

    public String beneficiaryRoutingGeneration(UUID accountId) {
        return jdbc.sql("""
                SELECT b.ifsc || CASE WHEN a.branch_routing_revision = 0 THEN ''
                    ELSE ':' || a.branch_routing_revision::text END
                FROM account a JOIN branch b ON b.id = a.branch_id WHERE a.id = :account
                """).param("account", accountId).query(String.class).single();
    }

    public Recipient transferIdentity(UUID accountId) {
        return jdbc.sql("""
                SELECT a.account_number, b.ifsc, c.full_name FROM account a
                JOIN branch b ON b.id = a.branch_id JOIN customer c ON c.id = a.customer_id WHERE a.id = :account
                """).param("account", accountId).query(AccountReadStore::recipient).single();
    }

    private static Recipient recipient(ResultSet row, int index) throws SQLException {
        return new Recipient(row.getString("account_number"), row.getString("ifsc"), row.getString("full_name"));
    }



    public Page list(UUID customerId, AccountListQuery query) {
        var parameters = new MapSqlParameterSource("customer", customerId);
        var filters = new StringBuilder();
        if (query.status() != null) {
            filters.append(" AND a.status = :status");
            parameters.addValue("status", query.status().name());
        }
        if (query.accountType() != null) {
            filters.append(" AND a.account_type = :type");
            parameters.addValue("type", query.accountType().name());
        }

        long total = jdbc.sql("SELECT count(*) FROM account a WHERE a.customer_id = :customer" + filters)
                .paramSource(parameters).query(Long.class).single();
        long totalPages = total == 0 ? 0 : (total - 1) / query.pageSize() + 1;
        if (query.offset() >= total) {
            return new Page(List.of(), query.page(), query.pageSize(), total, totalPages);
        }
        parameters.addValue("limit", query.pageSize()).addValue("offset", query.offset());
        var items = jdbc.sql(SUMMARY + OWNED_ACCOUNTS + filters
                        + " ORDER BY a.created_at DESC, a.id DESC LIMIT :limit OFFSET :offset")
                .paramSource(parameters).query((row, index) -> summary(row)).list();
        return new Page(List.copyOf(items), query.page(), query.pageSize(), total, totalPages);
    }

    public Optional<Details> findOwned(UUID customerId, UUID accountId) {
        return jdbc.sql(SUMMARY + """
                        , a.created_at, a.updated_at, a.suspended_until, a.closure_cooling_ends_at, a.closed_at
                        """ + OWNED_ACCOUNTS + " AND a.id = :account")
                .param("customer", customerId).param("account", accountId)
                .query((row, index) -> {
                    var account = summary(row);
                    return new Details(account.accountId(), account.accountNumber(), account.accountType(), account.status(),
                            account.branch(), account.balance(), account.isPrimaryForDefaultPhoneUpi(),
                            instant(row, "created_at"), instant(row, "updated_at"), instant(row, "suspended_until"),
                            instant(row, "closure_cooling_ends_at"), instant(row, "closed_at"));
                }).optional();
    }

    private static Summary summary(ResultSet row) throws SQLException {
        var branch = new Branch(row.getObject("branch_id", UUID.class), row.getString("branch_code"), row.getString("ifsc"),
                row.getString("branch_name"));
        return new Summary(row.getObject("id", UUID.class), row.getString("account_number"),
                AccountType.valueOf(row.getString("account_type")), Status.valueOf(row.getString("status")),
                branch, row.getBigDecimal("balance"), row.getBoolean("primary_for_default_upi"));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}

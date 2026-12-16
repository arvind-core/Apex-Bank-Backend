package com.apexbank.modules.loan.infrastructure.persistence;

import com.apexbank.modules.loan.application.LoanApplications.Filters;
import com.apexbank.modules.loan.domain.LoanApplication.Status;
import com.apexbank.modules.loan.domain.LoanApplicationDetails;
import com.apexbank.modules.loan.domain.LoanTerms;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class LoanApplicationReadStore {
    private static final String APPLICATION_READ = """
            SELECT a.*, p.minimum_amount, p.maximum_amount, p.annual_interest_rate, p.minimum_tenure_months,
                   p.maximum_tenure_months, p.processing_fee_rate, p.early_closure_fee_rate, p.minimum_age,
                   p.maximum_age, p.minimum_trust_score, p.overdue_fee,
                   CASE WHEN a.status IN ('PENDING_REVIEW', 'OFFER_PENDING') AND a.valid_till <= :now
                        THEN 'EXPIRED' ELSE a.status END AS current_status
            FROM loan_application a
            JOIN loan_product_version v ON (v.product_id, v.version) = (a.loan_product_id, a.product_version)
            CROSS JOIN LATERAL jsonb_populate_record(null::loan_product, v.terms) p
            WHERE a.customer_id = :owner
            """;
    private final JdbcClient jdbc;

    public Optional<UUID> branchForUser(UUID userAccountId, UUID applicationId) {
        return jdbc.sql("""
                SELECT a.branch_id FROM loan_application a JOIN customer c ON c.id = a.customer_id
                WHERE a.id = :id AND c.user_account_id = :userId
                """).param("id", applicationId).param("userId", userAccountId).query(UUID.class).optional();
    }

    public Optional<LoanApplicationDetails> find(UUID owner, UUID id, Instant now) {
        return query(" AND a.id = :id", owner, now).param("id", id)
                .query(LoanApplicationReadStore::details).optional();
    }

    public LoanTerms frozenTerms(UUID productId, long version) {
        return jdbc.sql("""
                SELECT p.* FROM loan_product_version v
                CROSS JOIN LATERAL jsonb_populate_record(null::loan_product, v.terms) p
                WHERE v.product_id = :id AND v.version = :version
                """).param("id", productId).param("version", version)
                .query((row, index) -> LoanProductReadStore.terms(row)).single();
    }

    public List<LoanApplicationDetails> list(UUID owner, Instant now, Filters filters) {
        String where = """
                 AND (cast(:product AS uuid) IS NULL OR a.loan_product_id = :product)
                 AND a.created_at >= :createdFrom AND a.created_at < :createdTo
                 AND (cast(:status AS varchar) IS NULL OR :status = CASE
                      WHEN a.status IN ('PENDING_REVIEW', 'OFFER_PENDING') AND a.valid_till <= :now THEN 'EXPIRED'
                      ELSE a.status END)
                """;
        String sort = switch (filters.sort()) {
            case NEWEST -> " ORDER BY a.created_at DESC, a.id DESC";
            case OLDEST -> " ORDER BY a.created_at, a.id";
            case EARLIEST_DEADLINE -> " ORDER BY a.valid_till, a.id";
            case LATEST_DEADLINE -> " ORDER BY a.valid_till DESC, a.id DESC";
        };
        return query(where + sort + " LIMIT :limit OFFSET :offset", owner, now)
                .param("product", filters.productId()).param("status", filters.status() == null ? null : filters.status().name())
                .param("createdFrom", filters.createdFrom().atOffset(ZoneOffset.UTC))
                .param("createdTo", filters.createdTo().atOffset(ZoneOffset.UTC))
                .param("limit", filters.pageSize() + 1).param("offset", (long) filters.page() * filters.pageSize())
                .query(LoanApplicationReadStore::details).list();
    }

    private JdbcClient.StatementSpec query(String suffix, UUID owner, Instant now) {
        return jdbc.sql(APPLICATION_READ + suffix).param("owner", owner).param("now", now.atOffset(ZoneOffset.UTC));
    }

    private static LoanApplicationDetails details(ResultSet row, int index) throws SQLException {
        Status status = Status.valueOf(row.getString("current_status"));
        UUID destination = row.getObject("disbursement_account_id", UUID.class);
        Timestamp verified = row.getTimestamp("mandate_verified_at");
        return new LoanApplicationDetails(row.getObject("id", UUID.class), row.getObject("loan_product_id", UUID.class),
                row.getLong("product_version"), row.getObject("branch_id", UUID.class), destination, destination,
                verified == null ? null : verified.toInstant(), row.getBigDecimal("requested_amount"),
                row.getInt("requested_tenure_months"), LoanProductReadStore.terms(row), status, status == Status.PENDING_REVIEW,
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant(),
                row.getTimestamp("valid_till").toInstant());
    }

}

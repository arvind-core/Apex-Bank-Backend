package com.apexbank.modules.loan.infrastructure.persistence;

import com.apexbank.modules.loan.application.LoanApplications.Filters;
import com.apexbank.modules.loan.domain.LoanApplication.Decision;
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
    private static final String DEADLINE = "COALESCE(a.offer_valid_till, a.valid_till)";
    private static final String STATUS = "CASE WHEN a.status IN ('PENDING_REVIEW', 'OFFER_PENDING') AND "
            + DEADLINE + " <= :now THEN 'EXPIRED' ELSE a.status END";
    private static final String APPLICATION_READ = """
            SELECT a.*, coalesce(a.review_branch_id, a.branch_id) AS current_review_branch_id, p.minimum_amount, p.maximum_amount, p.annual_interest_rate, p.minimum_tenure_months,
                   p.maximum_tenure_months, p.processing_fee_rate, p.early_closure_fee_rate, p.minimum_age,
                   p.maximum_age, p.minimum_trust_score, p.overdue_fee,
                   %s AS current_status, %s AS current_deadline,
                   c.full_name, t.current_score, right(d.account_number, 4) AS destination_last_four, d.status AS destination_status
            FROM loan_application a
            JOIN loan_product_version v ON (v.product_id, v.version) = (a.loan_product_id, a.product_version)
            CROSS JOIN LATERAL jsonb_populate_record(null::loan_product, v.terms) p
            JOIN customer c ON c.id = a.customer_id
            LEFT JOIN trust_score t ON t.customer_id = c.id
            LEFT JOIN account d ON d.id = a.disbursement_account_id AND d.branch_id = coalesce(a.review_branch_id, a.branch_id)
            """.formatted(STATUS, DEADLINE);
    private final JdbcClient jdbc;

    public Optional<UUID> branchForUser(UUID userAccountId, UUID applicationId) {
        return jdbc.sql("""
                SELECT coalesce(a.review_branch_id, a.branch_id) FROM loan_application a JOIN customer c ON c.id = a.customer_id
                WHERE a.id = :id AND c.user_account_id = :userId
                """).param("id", applicationId).param("userId", userAccountId).query(UUID.class).optional();
    }

    public Optional<LoanApplicationDetails> find(UUID owner, UUID id, Instant now) {
        return query(" AND a.id = :id", owner, now).param("id", id)
                .query(LoanApplicationReadStore::details).optional();
    }

    public List<RecoveryCandidate> recoveryCandidates(Instant now, int limit) {
        return jdbc.sql("""
                SELECT id, coalesce(review_branch_id, branch_id) AS branch_id, customer_id FROM loan_application
                WHERE status = 'ACCEPTED_AWAITING_FUNDS' AND next_origination_attempt_at <= :now
                ORDER BY next_origination_attempt_at, id LIMIT :limit
                """).param("now", now.atOffset(ZoneOffset.UTC)).param("limit", limit)
                .query((row, index) -> new RecoveryCandidate(row.getObject("id", UUID.class),
                        row.getObject("branch_id", UUID.class), row.getObject("customer_id", UUID.class))).list();
    }

    public record RecoveryCandidate(UUID applicationId, UUID branchId, UUID customerId) {}

    public LoanTerms frozenTerms(UUID productId, long version) {
        return jdbc.sql("""
                SELECT p.* FROM loan_product_version v
                CROSS JOIN LATERAL jsonb_populate_record(null::loan_product, v.terms) p
                WHERE v.product_id = :id AND v.version = :version
                """).param("id", productId).param("version", version)
                .query((row, index) -> LoanProductReadStore.terms(row)).single();
    }

    public List<LoanApplicationDetails> list(UUID owner, Instant now, Filters filters) {
        return page(query(" WHERE a.customer_id = :owner" + pageSql(filters), now).param("owner", owner), filters)
                .query(LoanApplicationReadStore::details).list();
    }

    public Optional<ReviewRow> findAtBranch(UUID branch, UUID application, Instant now) {
        return query(" WHERE coalesce(a.review_branch_id, a.branch_id) = :branch AND a.id = :id", now).param("branch", branch).param("id", application)
                .query(LoanApplicationReadStore::reviewRow).optional();
    }

    public List<ReviewRow> listAtBranch(UUID branch, UUID customer, Instant now, Filters filters) {
        return page(query(" WHERE coalesce(a.review_branch_id, a.branch_id) = :branch AND (cast(:customer AS uuid) IS NULL OR a.customer_id = :customer)"
                + pageSql(filters), now).param("branch", branch).param("customer", customer), filters)
                .query(LoanApplicationReadStore::reviewRow).list();
    }

    private static String pageSql(Filters filters) {
        String where = """
                 AND (cast(:product AS uuid) IS NULL OR a.loan_product_id = :product)
                 AND a.created_at >= :createdFrom AND a.created_at < :createdTo
                 AND (cast(:status AS varchar) IS NULL OR :status = %s)
                """.formatted(STATUS);
        String sort = switch (filters.sort()) {
            case NEWEST -> " ORDER BY a.created_at DESC, a.id DESC";
            case OLDEST -> " ORDER BY a.created_at, a.id";
            case EARLIEST_DEADLINE -> " ORDER BY current_deadline, a.id";
            case LATEST_DEADLINE -> " ORDER BY current_deadline DESC, a.id DESC";
        };
        return where + sort + " LIMIT :limit OFFSET :offset";
    }

    private static JdbcClient.StatementSpec page(JdbcClient.StatementSpec query, Filters filters) {
        return query.param("product", filters.productId()).param("status", filters.status() == null ? null : filters.status().name())
                .param("createdFrom", filters.createdFrom().atOffset(ZoneOffset.UTC))
                .param("createdTo", filters.createdTo().atOffset(ZoneOffset.UTC))
                .param("limit", filters.pageSize() + 1).param("offset", (long) filters.page() * filters.pageSize());
    }

    private JdbcClient.StatementSpec query(String suffix, UUID owner, Instant now) {
        return query(" WHERE a.customer_id = :owner" + suffix, now).param("owner", owner);
    }

    private JdbcClient.StatementSpec query(String suffix, Instant now) {
        return jdbc.sql(APPLICATION_READ + suffix).param("now", now.atOffset(ZoneOffset.UTC));
    }

    private static LoanApplicationDetails details(ResultSet row, int index) throws SQLException {
        Status status = Status.valueOf(row.getString("current_status"));
        UUID destination = row.getObject("disbursement_account_id", UUID.class);
        Timestamp verified = row.getTimestamp("mandate_verified_at");
        int tenure = row.getInt("requested_tenure_months");
        LoanTerms terms = LoanProductReadStore.terms(row);
        return new LoanApplicationDetails(row.getObject("id", UUID.class), row.getObject("loan_product_id", UUID.class),
                row.getLong("product_version"), row.getObject("current_review_branch_id", UUID.class), destination, destination,
                verified == null ? null : verified.toInstant(), row.getBigDecimal("requested_amount"),
                tenure, terms, status, status == Status.PENDING_REVIEW,
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("updated_at").toInstant(),
                row.getTimestamp("current_deadline").toInstant(), review(row, terms, tenure), row.getObject("loan_id", UUID.class),
                row.getBoolean("replacement_required"));
    }

    private static LoanApplicationDetails.Review review(ResultSet row, LoanTerms terms, int tenure) throws SQLException {
        String decision = row.getString("manager_decision");
        Timestamp responded = row.getTimestamp("offer_responded_at");
        return decision == null ? null : LoanApplicationDetails.Review.from(Decision.valueOf(decision),
                row.getString("review_reason"), row.getTimestamp("reviewed_at").toInstant(), row.getObject("offer_id", UUID.class),
                row.getBigDecimal("approved_amount"), responded == null ? null : responded.toInstant(), terms, tenure);
    }

    private static ReviewRow reviewRow(ResultSet row, int index) throws SQLException {
        return new ReviewRow(details(row, index), row.getObject("customer_id", UUID.class), row.getString("full_name"),
                row.getInt("submitted_age"), row.getInt("submitted_trust_score"), row.getObject("current_score", Integer.class),
                row.getString("destination_last_four"), row.getString("destination_status"),
                row.getObject("reviewing_manager_id", UUID.class));
    }

    public record ReviewRow(LoanApplicationDetails application, UUID customerId, String applicantName, int submittedAge,
                            int submittedTrustScore, Integer currentTrustScore, String destinationLastFour,
                            String destinationStatus, UUID reviewingManagerId) {}
}

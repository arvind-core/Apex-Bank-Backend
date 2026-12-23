package com.apexbank.modules.dashboard.infrastructure;

import com.apexbank.modules.dashboard.application.PendingRequests.Direction;
import com.apexbank.modules.dashboard.application.PendingRequests.Filter;
import com.apexbank.modules.dashboard.application.PendingRequests.Item;
import com.apexbank.modules.dashboard.application.PendingRequests.Navigation;
import com.apexbank.modules.dashboard.application.PendingRequests.Type;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class PendingRequestReadStore {
    // Every arm owns its authorization and stage predicate. Count and page use the same union.
    private static final String ACTIVE_REQUESTS = """
            WITH pending(request_type, id, status, created_at, valid_till, cancellable, direction, card_id, hint) AS (
                SELECT 'ACCOUNT_CLOSURE', r.id, r.status, r.created_at, r.valid_till, true,
                       NULL::text, NULL::uuid, '****' || right(a.account_number, 4)
                  FROM account_closure_request r
                  JOIN account a ON (a.id, a.customer_id) = (r.account_id, r.customer_id)
                 WHERE r.customer_id = :owner AND r.status = 'PENDING' AND r.valid_till > :closureCutoff
                UNION ALL
                SELECT 'BRANCH_TRANSFER', r.id, r.status, r.created_at,
                       CASE WHEN r.status IN ('SCHEDULED', 'PROCESSING') THEN NULL ELSE r.valid_till END,
                       r.status NOT IN ('SCHEDULED', 'PROCESSING'), NULL, NULL,
                       '****' || right(a.account_number, 4)
                  FROM branch_transfer_request r
                  JOIN account a ON (a.id, a.customer_id) = (r.account_id, r.customer_id)
                 WHERE r.customer_id = :owner AND (
                       r.status IN ('SCHEDULED', 'PROCESSING') OR
                       (r.status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL')
                        AND r.valid_till > :asOf))
                UNION ALL
                SELECT 'PROFILE_CHANGE', id, status, created_at, valid_till, true, NULL, NULL, NULL
                  FROM customer_profile_change_request
                 WHERE customer_id = :owner AND status = 'PENDING' AND valid_till > :asOf
                UNION ALL
                SELECT 'LOAN_APPLICATION', id, status, created_at, coalesce(offer_valid_till, valid_till),
                       status = 'PENDING_REVIEW', NULL, NULL, NULL
                  FROM loan_application
                 WHERE customer_id = :owner AND status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
                   AND coalesce(offer_valid_till, valid_till) > :asOf
                UNION ALL
                SELECT 'CREDIT_CARD_APPLICATION', id, status, created_at, valid_till, false, NULL, NULL, NULL
                  FROM credit_card_application
                 WHERE customer_id = :owner AND status = 'APPLICATION' AND valid_till > :asOf
                UNION ALL
                SELECT 'DEBIT_CARD_LIMIT', r.id, r.status, r.created_at, r.valid_till, false, NULL, c.id,
                       '************' || c.last_four
                  FROM card_limit_request r
                  JOIN debit_card c ON (c.id, c.account_id) = (r.debit_card_id, r.account_id)
                  JOIN account a ON (a.id, a.customer_id) = (r.account_id, r.customer_id)
                 WHERE r.customer_id = :owner AND r.status = 'PENDING' AND r.valid_till > :asOf
                UNION ALL
                SELECT 'CREDIT_CARD_LIMIT', r.id, r.status, r.created_at, r.valid_till, false, NULL, c.id,
                       '************' || c.last_four
                  FROM card_limit_request r
                  JOIN credit_card c ON (c.id, c.customer_id) = (r.credit_card_id, r.customer_id)
                 WHERE r.customer_id = :owner AND r.status = 'PENDING' AND r.valid_till > :asOf
                UNION ALL
                SELECT 'MONEY_REQUEST', id, status, created_at, valid_till, requester_customer_id = :owner,
                       CASE WHEN requester_customer_id = :owner THEN 'OUTGOING' ELSE 'INCOMING' END,
                       NULL, NULL
                  FROM money_request
                 WHERE (requester_customer_id = :owner OR payer_customer_id = :owner)
                   AND status = 'PENDING' AND valid_till > :asOf
                UNION ALL
                SELECT 'SCHEDULED_PAYMENT', r.id, r.status, r.created_at,
                       CASE WHEN r.status = 'SCHEDULED' THEN r.execution_deadline END,
                       r.status = 'SCHEDULED', NULL, NULL, '****' || right(a.account_number, 4)
                  FROM scheduled_payment r
                  JOIN account a ON (a.id, a.customer_id) = (r.source_account_id, r.source_customer_id)
                 WHERE r.source_customer_id = :owner AND (
                       r.status = 'PROCESSING' OR (r.status = 'SCHEDULED' AND r.execution_deadline >= :asOf))
            )
            """;
    private static final String SCOPE = """
             FROM pending
            WHERE (cast(:type AS text) IS NULL OR request_type = :type)
              AND (cast(:status AS text) IS NULL OR status = :status)
            """;

    private final JdbcClient jdbc;

    public long count(UUID owner, Filter filter, Instant asOf, Instant closureCutoff) {
        return query("SELECT count(*)" + SCOPE, owner, filter, asOf, closureCutoff).query(Long.class).single();
    }

    public List<Item> list(UUID owner, Filter filter, Instant asOf, Instant closureCutoff) {
        String order = filter.ascending() ? "ASC" : "DESC";
        return query("SELECT request_type, id, status, created_at, valid_till, cancellable, direction, card_id, hint"
                + SCOPE + " ORDER BY created_at " + order + ", request_type COLLATE \"C\", id LIMIT :size OFFSET :offset",
                owner, filter, asOf, closureCutoff)
                .param("size", filter.pageSize()).param("offset", filter.page() * filter.pageSize())
                .query((row, index) -> item(row)).list();
    }

    private JdbcClient.StatementSpec query(String statement, UUID owner, Filter filter, Instant asOf, Instant closureCutoff) {
        return jdbc.sql(ACTIVE_REQUESTS + statement)
                .param("owner", owner)
                .param("type", filter.type() == null ? null : filter.type().name())
                .param("status", filter.status() == null ? null : filter.status().name())
                .param("asOf", asOf.atOffset(ZoneOffset.UTC)).param("closureCutoff", closureCutoff.atOffset(ZoneOffset.UTC));
    }

    private static Item item(ResultSet row) throws SQLException {
        Type type = Type.valueOf(row.getString("request_type"));
        UUID id = row.getObject("id", UUID.class);
        UUID card = row.getObject("card_id", UUID.class);
        String direction = row.getString("direction");
        String status = row.getString("status");
        var deadline = row.getObject("valid_till", OffsetDateTime.class);
        return new Item(type, id, status, row.getObject("created_at", OffsetDateTime.class).toInstant(),
                deadline == null ? null : deadline.toInstant(), summary(type, status), row.getBoolean("cancellable"),
                direction == null ? null : Direction.valueOf(direction), row.getString("hint"),
                new Navigation("/api/v1/" + detailPath(type, id, card), card));
    }

    private static String summary(Type type, String status) {
        return switch (type) {
            case ACCOUNT_CLOSURE -> "Account closure request";
            case BRANCH_TRANSFER -> "Account branch transfer";
            case PROFILE_CHANGE -> "Profile change request";
            case LOAN_APPLICATION -> switch (status) {
                case "OFFER_PENDING" -> "Loan offer";
                case "ACCEPTED_AWAITING_FUNDS" -> "Accepted loan offer awaiting funds";
                default -> "Loan application";
            };
            case CREDIT_CARD_APPLICATION -> "Credit card application";
            case DEBIT_CARD_LIMIT -> "Debit card limit request";
            case CREDIT_CARD_LIMIT -> "Credit card limit request";
            case MONEY_REQUEST -> "Money request";
            case SCHEDULED_PAYMENT -> "Scheduled payment";
        };
    }

    private static String detailPath(Type type, UUID id, UUID card) {
        return switch (type) {
            case ACCOUNT_CLOSURE -> "account-closure-requests/" + id;
            case BRANCH_TRANSFER -> "branch-transfer-requests/" + id;
            case PROFILE_CHANGE -> "customer-profile-change-requests/" + id;
            case LOAN_APPLICATION -> "loan-applications/" + id;
            case CREDIT_CARD_APPLICATION -> "credit-card-applications/" + id;
            case DEBIT_CARD_LIMIT -> "debit-cards/" + card;
            case CREDIT_CARD_LIMIT -> "credit-cards/" + card + "/limit-requests/" + id;
            case MONEY_REQUEST -> "money-requests/" + id;
            case SCHEDULED_PAYMENT -> "scheduled-payments/" + id;
        };
    }
}

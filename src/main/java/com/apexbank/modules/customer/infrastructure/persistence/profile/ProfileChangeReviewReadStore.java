package com.apexbank.modules.customer.infrastructure.persistence.profile;

import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Filter;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Page;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.RequestType;
import com.apexbank.modules.customer.application.profile.ProfileChangeReviews.Summary;
import com.apexbank.modules.customer.domain.profile.ProfileChangeRequest.Status;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class ProfileChangeReviewReadStore {
    private static final String TYPE = """
            CASE WHEN jsonb_exists(proposed_changes, 'fullName') AND jsonb_exists(proposed_changes, 'address') THEN 'FULL_NAME_AND_ADDRESS'
                 WHEN jsonb_exists(proposed_changes, 'fullName') THEN 'FULL_NAME' ELSE 'ADDRESS' END
            """;

    private static final String FILTERED_ROWS = """
            FROM customer_profile_change_request
            WHERE branch_id = :branch AND (status <> 'PENDING' OR valid_till > :now)
                AND (CAST(:status AS text) IS NULL OR status = :status)
                AND (CAST(:owner AS uuid) IS NULL OR customer_id = :owner)
                AND (CAST(:fromTime AS timestamptz) IS NULL OR created_at >= :fromTime)
                AND (CAST(:untilTime AS timestamptz) IS NULL OR created_at < :untilTime)
            """ + " AND (CAST(:type AS text) IS NULL OR (" + TYPE + ") = :type)";

    private final JdbcClient jdbc;

    public Optional<Owner> route(UUID branch, UUID request) {
        return jdbc.sql("""
                SELECT c.id, c.user_account_id FROM customer_profile_change_request r
                JOIN customer c ON c.id = r.customer_id WHERE r.id = :request AND r.branch_id = :branch
                """).param("request", request).param("branch", branch)
                .query((row, index) -> new Owner(row.getObject(1, UUID.class), row.getObject(2, UUID.class)))
                .optional();
    }

    public Page list(UUID branch, Filter filter, Instant now) {
        String direction = filter.ascending() ? "ASC" : "DESC";
        var rows = bind("SELECT id, customer_id, status, created_at, valid_till, " + TYPE + " AS request_type "
                + FILTERED_ROWS + " ORDER BY created_at " + direction + ", id " + direction + " LIMIT :limit OFFSET :offset",
                branch, filter, now).param("limit", filter.pageSize()).param("offset", (long) filter.page() * filter.pageSize())
                .query((row, index) -> new Summary(row.getObject("id", UUID.class), row.getObject("customer_id", UUID.class),
                        Status.valueOf(row.getString("status")), RequestType.valueOf(row.getString("request_type")),
                        row.getObject("created_at", OffsetDateTime.class).toInstant(),
                        row.getObject("valid_till", OffsetDateTime.class).toInstant())).list();
        long count = bind("SELECT count(*) " + FILTERED_ROWS, branch, filter, now).query(Long.class).single();
        return new Page(rows, filter.page(), filter.pageSize(), count, Math.ceilDiv(count, filter.pageSize()));
    }

    private JdbcClient.StatementSpec bind(String sql, UUID branch, Filter filter, Instant now) {
        return jdbc.sql(sql).param("branch", branch).param("now", now.atOffset(ZoneOffset.UTC))
                .param("status", filter.status() == null ? null : filter.status().name())
                .param("owner", filter.customerId())
                .param("type", filter.requestType() == null ? null : filter.requestType().name())
                .param("fromTime", filter.from()).param("untilTime", filter.until());
    }

    public record Owner(UUID customerId, UUID userId) {}
}

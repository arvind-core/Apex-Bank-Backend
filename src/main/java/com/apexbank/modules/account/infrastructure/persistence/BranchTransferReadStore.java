package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.application.branchtransfer.BranchTransferViews.*;
import com.apexbank.modules.account.domain.BranchTransferRequest.Outcome;
import com.apexbank.modules.account.domain.BranchTransferRequest.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class BranchTransferReadStore {
    private static final String PENDING = "('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL')";
    private static final String LIVE = "(r.status NOT IN " + PENDING + " OR r.valid_till > :now)";
    private static final String QUEUE = """
            ((r.status = 'PENDING_CURRENT_BRANCH_APPROVAL' AND r.source_branch_id = :scope)
            OR (r.status = 'PENDING_DESTINATION_BRANCH_APPROVAL' AND r.destination_branch_id = :scope))
            """;
    private static final String PROJECTION = """
            SELECT r.*, s.branch_code AS source_code, d.branch_code AS destination_code
            FROM branch_transfer_request r JOIN branch s ON s.id = r.source_branch_id
            JOIN branch d ON d.id = r.destination_branch_id
            """;

    private final JdbcClient jdbc;

    public Optional<UUID> ownedAccountBranch(UUID user, UUID account) {
        return jdbc.sql("""
                SELECT a.branch_id FROM account a JOIN customer c ON c.id = a.customer_id
                WHERE a.id = :account AND c.user_account_id = :user
                """).param("account", account).param("user", user).query(UUID.class).optional();
    }

    public Optional<Route> route(UUID id) {
        return jdbc.sql("""
                SELECT account_id, customer_id, source_branch_id, destination_branch_id
                FROM branch_transfer_request WHERE id = :id
                """).param("id", id).query((row, index) -> new Route(uuid(row, "account_id"), uuid(row, "customer_id"),
                        uuid(row, "source_branch_id"), uuid(row, "destination_branch_id"))).optional();
    }

    public Optional<Details> get(UUID id, UUID scope, boolean manager, Instant now) {
        String ownership = manager ? QUEUE : "r.customer_id = :scope";
        return jdbc.sql(PROJECTION + " WHERE r.id = :id AND " + ownership + " AND " + LIVE)
                .param("id", id).param("scope", scope).param("now", now.atOffset(ZoneOffset.UTC))
                .query(BranchTransferReadStore::details).optional();
    }

    public Optional<Details> result(UUID id) {
        return jdbc.sql(PROJECTION + " WHERE r.id = :id").param("id", id)
                .query(BranchTransferReadStore::details).optional();
    }

    public Page list(UUID scope, boolean manager, Filter filter, Instant now) {
        var params = new MapSqlParameterSource("scope", scope).addValue("now", now.atOffset(ZoneOffset.UTC));
        var where = new StringBuilder(" WHERE ").append(manager ? QUEUE : "r.customer_id = :scope")
                .append(" AND ").append(LIVE);
        if (filter.accountId() != null) {
            where.append(" AND r.account_id = :account");
            params.addValue("account", filter.accountId());
        }
        if (filter.status() != null) {
            where.append(" AND r.status = :status");
            params.addValue("status", filter.status().name());
        }
        long count = jdbc.sql("SELECT count(*) FROM branch_transfer_request r" + where)
                .paramSource(params).query(Long.class).single();
        long pages = count == 0 ? 0 : (count - 1) / filter.pageSize() + 1;
        if (filter.offset() >= count) {
            return new Page(List.of(), filter.page(), filter.pageSize(), count, pages);
        }
        String ordering = filter.oldestFirst() ? " ORDER BY r.created_at, r.id" : " ORDER BY r.created_at DESC, r.id DESC";
        params.addValue("limit", filter.pageSize()).addValue("offset", filter.offset());
        var rows = jdbc.sql(PROJECTION + where + ordering + " LIMIT :limit OFFSET :offset")
                .paramSource(params).query(BranchTransferReadStore::details).list();
        return new Page(rows, filter.page(), filter.pageSize(), count, pages);
    }

    public List<Due> due(Instant now, Due after, int limit) {
        return due(now, after, limit, null);
    }

    public List<Due> due(Instant now, Due after, int limit, Instant plannedSlot) {
        return jdbc.sql("""
                SELECT id, scheduled_at FROM branch_transfer_request
                WHERE status IN ('SCHEDULED', 'PROCESSING') AND scheduled_at <= :now
                  AND (scheduled_at, id) > (:afterTime, :afterId)
                  AND (CAST(:slot AS timestamptz) IS NULL OR scheduled_at = :slot)
                ORDER BY scheduled_at, id LIMIT :limit
                """).param("now", now.atOffset(ZoneOffset.UTC)).param("afterTime", after.slot().atOffset(ZoneOffset.UTC))
                .param("slot", plannedSlot == null ? null : plannedSlot.atOffset(ZoneOffset.UTC),
                        java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("afterId", after.id()).param("limit", limit)
                .query((row, index) -> new Due(uuid(row, "id"), instant(row, "scheduled_at"))).list();
    }

    public boolean lockRelocationOwner(UUID owner) {
        var user = jdbc.sql("SELECT user_account_id FROM customer WHERE id = :owner")
                .param("owner", owner).query(UUID.class).optional();
        return user.isPresent() && jdbc.sql("SELECT id FROM user_account WHERE id = :user AND status = 'ACTIVE' FOR UPDATE")
                .param("user", user.get()).query(UUID.class).optional().isPresent()
                && jdbc.sql("SELECT id FROM customer WHERE id = :owner AND user_account_id = :user FOR UPDATE")
                .param("owner", owner).param("user", user.get()).query(UUID.class).optional().isPresent();
    }

    public record Due(UUID id, Instant slot) {}

    public boolean hasOpen(UUID account) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM branch_transfer_request WHERE account_id = :account
                AND status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL', 'SCHEDULED', 'PROCESSING'))
                """).param("account", account).query(Boolean.class).single();
    }

    public List<UUID> removeExpiredForAccount(UUID account, Instant now) {
        return jdbc.sql("DELETE FROM branch_transfer_request WHERE account_id = :account AND valid_till <= :now"
                        + " AND status IN " + PENDING + " RETURNING id")
                .param("account", account).param("now", now.atOffset(ZoneOffset.UTC)).query(UUID.class).list();
    }

    public List<UUID> removeExpiredBatch(Instant now) {
        return removeExpiredBatch(now, 100);
    }

    public List<UUID> removeExpiredBatch(Instant now, int batchSize) {
        return jdbc.sql("""
                DELETE FROM branch_transfer_request WHERE id IN (
                    SELECT id FROM branch_transfer_request WHERE valid_till <= :now AND status IN
                """ + PENDING + " ORDER BY valid_till, id LIMIT :batchSize FOR UPDATE SKIP LOCKED) RETURNING id")
                .param("now", now.atOffset(ZoneOffset.UTC)).param("batchSize", batchSize).query(UUID.class).list();
    }

    private static Details details(ResultSet row, int index) throws SQLException {
        String rawOutcome = row.getString("outcome");
        var outcome = rawOutcome == null ? null : Outcome.valueOf(rawOutcome);
        var status = Status.valueOf(row.getString("status"));
        boolean pending = status == Status.PENDING_CURRENT_BRANCH_APPROVAL || status == Status.PENDING_DESTINATION_BRANCH_APPROVAL;
        return new Details(uuid(row, "id"), uuid(row, "account_id"),
                new Branch(uuid(row, "source_branch_id"), row.getString("source_code")),
                new Branch(uuid(row, "destination_branch_id"), row.getString("destination_code")),
                status, instant(row, "created_at"), instant(row, "valid_till"), row.getString("reason"),
                outcome == Outcome.SOURCE_REJECTED ? null : instant(row, "source_reviewed_at"),
                outcome == Outcome.DESTINATION_REJECTED ? null : instant(row, "destination_reviewed_at"),
                instant(row, "scheduled_at"), instant(row, "resolved_at"), outcome,
                outcome == Outcome.SOURCE_REJECTED ? row.getString("source_review_reason")
                        : outcome == Outcome.DESTINATION_REJECTED ? row.getString("destination_review_reason") : null,
                pending);
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        var value = row.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return row.getObject(column, UUID.class);
    }

    public record Route(UUID accountId, UUID customerId, UUID sourceBranch, UUID destinationBranch) {}
}

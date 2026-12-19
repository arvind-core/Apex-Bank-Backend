package com.apexbank.modules.organization.infrastructure.persistence;

import java.sql.ResultSet;
import java.sql.SQLException;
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
public class BranchDecommissionStore {
    private final JdbcClient jdbc;

    public boolean reserved(UUID branch, boolean sourceOnly) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM branch_decommission_reservation
                    WHERE branch_id = :branch AND (NOT :sourceOnly OR is_source))
                """).param("branch", branch).param("sourceOnly", sourceOnly).query(Boolean.class).single();
    }

    public boolean hasPendingFunding(UUID branch) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM branch_funding_request WHERE branch_id = :branch AND status = 'PENDING')
                """).param("branch", branch).query(Boolean.class).single();
    }

    public boolean hasUnresolvedTransfer(UUID branch, Instant now) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM branch_transfer_request
                    WHERE (source_branch_id = :branch OR destination_branch_id = :branch)
                    AND (status IN ('SCHEDULED', 'PROCESSING') OR (status IN
                        ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL') AND valid_till > :now)))
                """).param("branch", branch).param("now", now.atOffset(ZoneOffset.UTC)).query(Boolean.class).single();
    }

    public boolean hasValidPositions(UUID branch) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM branch_financial_position p
                    JOIN ledger_account funds ON funds.id = p.funding_account_id
                    LEFT JOIN ledger_account backing ON backing.account_code = 'CUSTOMER_DEPOSIT_BACKING:' || p.branch_id
                    LEFT JOIN ledger_account liability ON liability.account_code = 'CUSTOMER_DEPOSIT_LIABILITY:' || p.branch_id
                    WHERE p.branch_id = :branch AND funds.status = 'ACTIVE'
                    AND ((backing.id IS NULL AND liability.id IS NULL AND p.customer_deposit_position = 0)
                        OR (backing.status = 'ACTIVE' AND liability.status = 'ACTIVE'
                            AND backing.balance = p.customer_deposit_position AND liability.balance = p.customer_deposit_position)))
                """).param("branch", branch).query(Boolean.class).single();
    }

    public boolean usedKey(UUID actor, String digest) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT FROM branch_decommission WHERE actor_id = :actor AND key_digest = :digest)
                """).param("actor", actor).param("digest", digest).query(Boolean.class).single();
    }

    public void insert(UUID id, UUID source, UUID destination, UUID actor, String digest, String reason,
                       Instant requestedAt, Instant slot) {
        jdbc.sql("""
                INSERT INTO branch_decommission (id, source_branch_id, destination_branch_id, actor_id,
                    key_digest, reason, requested_at, original_slot, scheduled_at, updated_at, status)
                VALUES (:id, :source, :destination, :actor, :key, :reason, :now, :slot, :slot, :now, 'SCHEDULED')
                """).param("id", id).param("source", source).param("destination", destination)
                .param("actor", actor).param("key", digest).param("reason", reason)
                .param("now", requestedAt.atOffset(ZoneOffset.UTC)).param("slot", slot.atOffset(ZoneOffset.UTC)).update();
    }

    public Optional<Operation> find(UUID source, UUID operation) {
        return jdbc.sql("""
                SELECT * FROM branch_decommission WHERE id = :operation AND source_branch_id = :source
                """).param("source", source).param("operation", operation).query(BranchDecommissionStore::read).optional();
    }

    private static Operation read(ResultSet row, int number) throws SQLException {
        return new Operation(row.getObject("id", UUID.class), row.getObject("source_branch_id", UUID.class),
                row.getObject("destination_branch_id", UUID.class), row.getObject("actor_id", UUID.class),
                row.getString("reason"), instant(row, "requested_at"), instant(row, "original_slot"),
                instant(row, "scheduled_at"), instant(row, "updated_at"), row.getString("status"),
                row.getInt("attempts"), row.getString("outcome"), row.getObject("funds_return_event_id", UUID.class),
                row.getObject("deposit_relocation_event_id", UUID.class));
    }

    private static Instant instant(ResultSet row, String column) throws SQLException {
        return row.getObject(column, OffsetDateTime.class).toInstant();
    }

    public record Operation(UUID id, UUID source, UUID destination, UUID actor, String reason, Instant requestedAt,
                            Instant originalSlot, Instant scheduledAt, Instant updatedAt, String status, int attempts,
                            String outcome, UUID fundsEvent, UUID depositsEvent) {
        @Override public String toString() { return "BranchDecommissionOperation[REDACTED]"; }
    }
}

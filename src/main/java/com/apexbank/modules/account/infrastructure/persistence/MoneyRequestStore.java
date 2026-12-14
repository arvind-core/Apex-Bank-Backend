package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.application.moneyrequest.MoneyRequests.Direction;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class MoneyRequestStore {
    private static final String PARTICIPANT = "(requester_customer_id = :customer OR payer_customer_id = :customer)";
    private final JdbcClient jdbc;

    /** Take participant FK locks before account and UPI locks, including for requests in opposite directions. */
    public void lockParticipants(UUID requester, UUID payerAccount) {
        jdbc.sql("""
                SELECT id FROM customer
                WHERE id = :requester OR id = (SELECT customer_id FROM account WHERE id = :payerAccount)
                ORDER BY id FOR KEY SHARE
                """).param("requester", requester).param("payerAccount", payerAccount).query(UUID.class).list();
    }

    public Optional<String> eligiblePayerName(UUID payer) {
        return jdbc.sql("""
                SELECT c.full_name FROM customer c JOIN user_account u ON u.id = c.user_account_id
                WHERE c.id = :payer AND u.status = 'ACTIVE'
                    AND NOT EXISTS (SELECT 1 FROM employee e WHERE e.user_account_id = u.id)
                """).param("payer", payer).query(String.class).optional();
    }

    public void insert(Stored row) {
        jdbc.sql("""
                INSERT INTO money_request (id, requester_customer_id, payer_customer_id, requester_account_id,
                    requester_upi_id, requester_upi_snapshot, requester_account_number_snapshot,
                    requester_display_name_snapshot, payer_upi_snapshot, payer_display_name_snapshot,
                    amount, remark, status, created_at, valid_till)
                VALUES (:id, :requester, :payer, :account, :upi, :requesterAddress, :accountNumber,
                    :requesterName, :payerAddress, :payerName, :amount, :remark, 'PENDING', :created, :valid)
                """).param("id", row.id()).param("requester", row.requester()).param("payer", row.payer())
                .param("account", row.requesterAccount()).param("upi", row.requesterUpi())
                .param("requesterAddress", row.requesterAddress()).param("accountNumber", row.accountNumber())
                .param("requesterName", row.requesterName()).param("payerAddress", row.payerAddress())
                .param("payerName", row.payerName()).param("amount", row.amount()).param("remark", row.remark())
                .param("created", atUtc(row.createdAt())).param("valid", atUtc(row.validTill())).update();
    }

    public Optional<Stored> find(UUID customer, UUID id) {
        return jdbc.sql("SELECT * FROM money_request WHERE id = :id AND " + PARTICIPANT)
                .param("id", id).param("customer", customer).query(MoneyRequestStore::row).optional();
    }

    public Optional<Stored> lock(UUID customer, UUID id, Direction direction) {
        return jdbc.sql("SELECT * FROM money_request WHERE id = :id AND " + participant(direction) + " FOR UPDATE")
                .param("id", id).param("customer", customer).query(MoneyRequestStore::row).optional();
    }

    /** The caller holds the request row lock. */
    public void delete(UUID id) {
        if (jdbc.sql("DELETE FROM money_request WHERE id = :id").param("id", id).update() != 1) {
            throw new IllegalStateException("Locked money request is missing");
        }
    }

    public int removeExpiredBatch(Instant cutoff, int batchSize) {
        return jdbc.sql("""
                WITH expired AS (
                    SELECT id FROM money_request
                    WHERE valid_till <= :cutoff
                    ORDER BY valid_till, id
                    LIMIT :batchSize FOR UPDATE SKIP LOCKED
                )
                DELETE FROM money_request AS request USING expired
                WHERE request.id = expired.id AND request.valid_till <= :cutoff
                """).param("cutoff", atUtc(cutoff)).param("batchSize", batchSize).update();
    }

    public ResultPage list(UUID customer, Direction direction, Instant now, int page, int size) {
        String filter = " FROM money_request WHERE " + participant(direction) + " AND valid_till > :now";
        var params = Map.of("customer", customer, "now", atUtc(now));
        long total = jdbc.sql("SELECT count(*)" + filter).params(params).query(Long.class).single();
        var items = jdbc.sql("SELECT *" + filter + " ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset")
                .params(params).param("size", size).param("offset", (long) page * size)
                .query(MoneyRequestStore::row).list();
        return new ResultPage(items, total);
    }

    private static String participant(Direction direction) {
        return switch (direction) {
            case INCOMING -> "payer_customer_id = :customer";
            case OUTGOING -> "requester_customer_id = :customer";
            case BOTH -> PARTICIPANT;
        };
    }

    private static OffsetDateTime atUtc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Stored row(ResultSet row, int index) throws SQLException {
        return new Stored(row.getObject("id", UUID.class), row.getObject("requester_customer_id", UUID.class),
                row.getObject("payer_customer_id", UUID.class), row.getObject("requester_account_id", UUID.class),
                row.getObject("requester_upi_id", UUID.class), row.getString("requester_upi_snapshot"),
                row.getString("requester_account_number_snapshot"), row.getString("requester_display_name_snapshot"),
                row.getString("payer_upi_snapshot"), row.getString("payer_display_name_snapshot"),
                row.getBigDecimal("amount"), row.getString("remark"),
                row.getObject("created_at", OffsetDateTime.class).toInstant(),
                row.getObject("valid_till", OffsetDateTime.class).toInstant());
    }

    public record ResultPage(List<Stored> items, long total) {}

    public record Stored(UUID id, UUID requester, UUID payer, UUID requesterAccount, UUID requesterUpi,
                         String requesterAddress, String accountNumber, String requesterName, String payerAddress,
                         String payerName, BigDecimal amount, String remark, Instant createdAt, Instant validTill) {
        @Override
        public String toString() {
            return "MoneyRequest[REDACTED]";
        }
    }
}

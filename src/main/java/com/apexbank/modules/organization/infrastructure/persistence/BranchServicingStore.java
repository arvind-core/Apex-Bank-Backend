package com.apexbank.modules.organization.infrastructure.persistence;

import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class BranchServicingStore {
    private static final int MAX_ROWS = 200;
    private static final String ACCOUNTS = "account WHERE branch_id = :source AND status <> 'CLOSED'";
    private static final String LOANS = "loan WHERE servicing_branch_id = :source AND status = 'ACTIVE'";
    private static final String LOAN_REVIEWS = """
            loan_application WHERE coalesce(review_branch_id, branch_id) = :source
            AND status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
            AND coalesce(offer_valid_till, valid_till) > :now
            """;
    private static final String CARDS = """
            credit_card WHERE coalesce(limit_review_branch_id, issuance_branch_id) = :source AND status <> 'CLOSED'
            """;
    private static final String CARD_REVIEWS = """
            credit_card_application WHERE branch_id = :source AND status = 'APPLICATION' AND valid_till > :now
            """;

    private static final String PROFILE_REVIEWS = """
            customer_profile_change_request WHERE branch_id = :source AND status = 'PENDING' AND valid_till > :now
            """;

    private final JdbcClient jdbc;

    /** Manager and branch locks precede customer identities, which precede accounts and servicing rows. */
    public void lockOwners(UUID source, Instant at) {
        var owners = Stream.of(ACCOUNTS, LOANS, LOAN_REVIEWS, CARDS, CARD_REVIEWS, PROFILE_REVIEWS)
                .flatMap(table -> bounded(table, "customer_id", source, at, false).stream()).distinct().toList();
        if (owners.isEmpty()) {
            return;
        }
        jdbc.sql("""
                SELECT u.id FROM user_account u JOIN customer c ON c.user_account_id = u.id
                WHERE c.id IN (:owners) ORDER BY u.id FOR NO KEY UPDATE OF u
                """).param("owners", owners).query(UUID.class).list();
        jdbc.sql("SELECT id FROM customer WHERE id IN (:owners) ORDER BY id FOR NO KEY UPDATE")
                .param("owners", owners).query(UUID.class).list();
    }

    public Work lockWork(UUID source, Instant at) {
        var loans = bounded(LOANS, "id", source, at, true);
        var loanReviews = bounded(LOAN_REVIEWS, "id", source, at, true);
        var cards = bounded(CARDS, "id", source, at, true);
        var cardReviews = bounded(CARD_REVIEWS, "id", source, at, true);
        List<UUID> limitReviews = cards.isEmpty() ? List.of() : requireBounded(jdbc.sql("""
                SELECT id FROM card_limit_request WHERE credit_card_id IN (:cards)
                    AND status = 'PENDING' AND valid_till > :now ORDER BY id LIMIT :limit FOR NO KEY UPDATE
                """).param("cards", cards).param("now", at.atOffset(ZoneOffset.UTC)).param("limit", MAX_ROWS + 1)
                .query(UUID.class).list());
        return new Work(loans, loanReviews, cards, cardReviews, limitReviews, bounded(PROFILE_REVIEWS, "id", source, at, true));
    }

    private List<UUID> bounded(String table, String column, UUID source, Instant at, boolean lock) {
        var query = jdbc.sql("SELECT " + column + " FROM " + table + " ORDER BY id LIMIT :limit"
                        + (lock ? " FOR NO KEY UPDATE" : ""))
                .param("source", source).param("limit", MAX_ROWS + 1);
        if (table.contains(":now")) {
            query.param("now", at.atOffset(ZoneOffset.UTC));
        }
        return requireBounded(query.query(UUID.class).list());
    }

    private static List<UUID> requireBounded(List<UUID> ids) {
        if (ids.size() > MAX_ROWS) {
            throw new ApexBankException("BRANCH_DECOMMISSION_CAPACITY", HttpStatus.CONFLICT,
                    "The branch exceeds the servicing limit for automated decommissioning.");
        }
        return ids;
    }

    public record Work(List<UUID> loans, List<UUID> loanReviews, List<UUID> cards, List<UUID> cardReviews,
                       List<UUID> limitReviews, List<UUID> profileReviews) {}
}

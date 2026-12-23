package com.apexbank.modules.dashboard.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.dashboard.infrastructure.PendingRequestReadStore;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.time.DatabaseTime;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class PendingRequests {
    private final AccountAccess access;
    private final PendingRequestReadStore reads;
    private final Clock clock;
    private final DatabaseTime databaseTime;

    public Page list(AuthenticatedIdentity actor, Filter filter) {
        return read(actor, filter, clock.instant().truncatedTo(ChronoUnit.MICROS));
    }

    /** Reuses the caller's as-of instant when composing a repeatable-read snapshot. */
    public Preview latest(AuthenticatedIdentity actor, Instant asOf) {
        var page = read(actor, new Filter(null, null, 0, 3, false), asOf);
        return new Preview(page.totalElements(), page.items());
    }

    private Page read(AuthenticatedIdentity actor, Filter filter, Instant asOf) {
        UUID owner = access.requireReadableCustomer(actor);
        Instant closureCutoff = databaseTime.now();
        long total = reads.count(owner, filter, asOf, closureCutoff);
        int offset = filter.page() * filter.pageSize();
        var rows = offset < total ? reads.list(owner, filter, asOf, closureCutoff) : List.<Item>of();
        return new Page(rows, filter.page(), filter.pageSize(), total, Math.ceilDiv(total, filter.pageSize()));
    }

    public enum Type {
        ACCOUNT_CLOSURE, BRANCH_TRANSFER, PROFILE_CHANGE, LOAN_APPLICATION, CREDIT_CARD_APPLICATION,
        DEBIT_CARD_LIMIT, CREDIT_CARD_LIMIT, MONEY_REQUEST, SCHEDULED_PAYMENT
    }

    public enum Status {
        PENDING, PENDING_CURRENT_BRANCH_APPROVAL, PENDING_DESTINATION_BRANCH_APPROVAL,
        SCHEDULED, PROCESSING, PENDING_REVIEW, OFFER_PENDING, ACCEPTED_AWAITING_FUNDS, APPLICATION
    }

    public enum Direction { INCOMING, OUTGOING }

    public record Filter(Type type, Status status, int page, int pageSize, boolean ascending) {
        public Filter {
            if (page < 0 || page > 1000 || pageSize < 1 || pageSize > 100) {
                throw new IllegalArgumentException("Invalid pending request page");
            }
        }
    }

    public record Navigation(String detailPath, UUID cardId) {}

    public record Item(Type requestType, UUID requestId, String status, Instant createdAt, Instant validTill,
                       String summary, boolean cancellationAllowed, Direction direction, String maskedHint,
                       Navigation navigation) {}

    public record Page(List<Item> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record Preview(long totalElements, List<Item> items) {}
}

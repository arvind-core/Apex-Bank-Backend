package com.apexbank.modules.notification.application;

import com.apexbank.modules.auth.application.identity.CurrentIdentityService;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationInboxStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class NotificationInbox {
    private final CurrentIdentityService identities;
    private final NotificationInboxStore store;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, Filters filters) {
        var current = identities.current(actor);
        long total = store.count(current, filters);
        long offset = (long) filters.page() * filters.pageSize();
        var items = offset < total ? store.page(current, filters, offset) : List.<Item>of();
        return new Page(items, filters.page(), filters.pageSize(), total,
                total == 0 ? 0 : (total - 1) / filters.pageSize() + 1);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Item get(AuthenticatedIdentity actor, UUID id) {
        return store.find(identities.current(actor), id).orElseThrow(NotificationInbox::notFound);
    }

    @Transactional
    public Item markRead(AuthenticatedIdentity actor, UUID id) {
        return store.markRead(identities.current(actor), id).orElseThrow(NotificationInbox::notFound);
    }

    @Transactional
    public ReadAll markAllRead(AuthenticatedIdentity actor) {
        return new ReadAll(store.markAllRead(identities.current(actor)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public UnreadCount unreadCount(AuthenticatedIdentity actor) {
        return new UnreadCount(store.count(identities.current(actor), Filters.UNREAD));
    }

    private static ApexBankException notFound() {
        return new ApexBankException("NOTIFICATION_NOT_FOUND", HttpStatus.NOT_FOUND, "Notification not found.");
    }

    public static ApexBankException invalidFilter() {
        return new ApexBankException("INVALID_NOTIFICATION_FILTER", HttpStatus.BAD_REQUEST, "Invalid notification filter.");
    }

    public enum Priority { LOW, NORMAL, HIGH }

    public record Filters(int page, int pageSize, Boolean read, Priority priority, NotificationType type,
                          OffsetDateTime from, OffsetDateTime until) {
        private static final Filters UNREAD = new Filters(0, 20, false, null, null, null, null);

        public Filters {
            if (page < 0 || page > 1_000 || pageSize < 1 || pageSize > 100
                    || from != null && until != null && !from.isBefore(until)) {
                throw invalidFilter();
            }
        }
    }

    public record Item(UUID id, Priority priority, boolean read, NotificationType type, String title, String message,
                       Instant createdAt, Instant validUntil, String deepLink) {}
    public record Page(List<Item> items, int page, int pageSize, long totalElements, long totalPages) {}
    public record ReadAll(long updatedCount) {}
    public record UnreadCount(long count) {}
}

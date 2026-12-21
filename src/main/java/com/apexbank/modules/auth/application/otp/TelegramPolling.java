package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.CachedMatch;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.Checkpoint;
import com.apexbank.shared.telegram.TelegramBot;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class TelegramPolling {
    private static final Duration BUDGET = Duration.ofSeconds(5);
    private static final Duration TRANSPORT_LIMIT = Duration.ofMillis(1400);
    private final TelegramLinkStore store;
    private final TelegramPollingCache cache;
    private final TransactionTemplate transaction;

    TelegramPolling(TelegramLinkStore store, TelegramPollingCache cache, PlatformTransactionManager transactions) {
        this.store = store;
        this.cache = cache;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setTimeout(1);
    }

    void poll(TelegramBot bot) {
        long deadline = System.nanoTime() + BUDGET.toNanos();
        UUID owner = UUID.randomUUID();
        var lease = transaction.execute(status -> store.acquire(owner));
        if (lease.isEmpty()) {
            return;
        }
        Long offset = lease.get().offset();
        try {
            for (int i = 0; i < 3; i++) {
                long remaining = deadline - System.nanoTime() - Duration.ofSeconds(1).toNanos();
                if (remaining <= 0) {
                    return;
                }
                Long requestOffset = offset;
                if (!Boolean.TRUE.equals(transaction.execute(status -> store.fence(owner)))) {
                    return;
                }
                remaining = Math.min(remaining, deadline - System.nanoTime() - Duration.ofSeconds(1).toNanos());
                if (remaining <= 0) {
                    return;
                }
                List<TelegramBot.Update> updates = bot.getUpdates(requestOffset,
                        Duration.ofNanos(Math.min(remaining, TRANSPORT_LIMIT.toNanos())));
                if (updates.isEmpty()) {
                    // Rebuild a missing mirror from committed state within the same fenced polling boundary.
                    if (deadline - System.nanoTime() > Duration.ofSeconds(1).toNanos()) {
                        var repair = transaction.execute(status -> store.fence(owner)
                                ? new CacheBatch(store.checkpoint().orElse(null), store.matchesForCache()) : null);
                        updateCache(repair);
                    }
                    return;
                }
                offset = checkpoint(updates, requestOffset);
                long nextOffset = offset;
                var committed = transaction.execute(status -> {
                    if (!store.fence(owner)) {
                        return null;
                    }
                    var matches = updates.stream().sorted(Comparator.comparingLong(TelegramBot.Update::id))
                            .filter(update -> update.privateChatId() != null && update.privateChatId() > 0
                                    && TelegramLinkTokens.valid(update.privateStartToken()))
                            .flatMap(update -> store.match(TelegramLinkTokens.hash(update.privateStartToken()),
                                    update.privateChatId()).stream()).toList();
                    if (!store.advance(owner, nextOffset)) {
                        status.setRollbackOnly();
                        return null;
                    }
                    return new CacheBatch(store.checkpoint().orElseThrow(), matches);
                });
                if (committed == null) {
                    return;
                }
                updateCache(committed);
                if (updates.size() < 100) {
                    return;
                }
            }
        } finally {
            transaction.executeWithoutResult(status -> store.release(owner));
        }
    }

    private void updateCache(CacheBatch batch) {
        if (batch != null) {
            cache.refresh(batch.checkpoint(), batch.matches());
        }
    }

    private record CacheBatch(Checkpoint checkpoint, List<CachedMatch> matches) {}

    private long checkpoint(List<TelegramBot.Update> updates, Long requested) {
        if (updates.size() > 100) {
            throw new TelegramBot.Unavailable();
        }
        long high = 0;
        var seen = new HashSet<Long>();
        for (var update : updates) {
            if (update.id() <= 0 || update.id() == Long.MAX_VALUE || !seen.add(update.id())
                    || requested != null && update.id() < requested) {
                throw new TelegramBot.Unavailable();
            }
            high = Math.max(high, update.id());
        }
        return high + 1;
    }
}

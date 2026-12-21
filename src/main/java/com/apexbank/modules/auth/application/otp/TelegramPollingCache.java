package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.CachedMatch;
import com.apexbank.modules.auth.infrastructure.persistence.telegram.TelegramLinkStore.Checkpoint;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
class TelegramPollingCache {
    private static final String PREFIX = "apexbank:telegram:{poll}:";
    static final String CHECKPOINT_KEY = PREFIX + "checkpoint";
    private static final Duration LIFETIME = Duration.ofMinutes(30);
    private static final DefaultRedisScript<Long> REFRESH = script();

    private final StringRedisTemplate redis;
    private final ThreadPoolExecutor writes = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(4), Thread.ofVirtual().name("telegram-cache").factory(),
            new ThreadPoolExecutor.DiscardPolicy());

    TelegramPollingCache(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void refresh(Checkpoint checkpoint, List<CachedMatch> matches) {
        if (checkpoint == null && matches.isEmpty()) {
            return;
        }
        writes.execute(() -> {
            try {
                writeCommitted(checkpoint, matches);
            } catch (DataAccessException unavailable) {
                // The cache never authorizes linking or selects an offset. A later pass can restore it.
            }
        });
    }

    void writeCommitted(Checkpoint checkpoint, List<CachedMatch> matches) {
        var keys = new ArrayList<String>(matches.size() + 1);
        var args = new ArrayList<String>(matches.size() + 2);
        keys.add(CHECKPOINT_KEY);
        args.add(checkpoint == null ? "" : versionedOffset(checkpoint));
        args.add(Long.toString(LIFETIME.toMillis()));
        Instant now = Instant.now();
        for (var match : matches) {
            long expiry = Math.min(now.plus(LIFETIME).toEpochMilli(), match.expiresAt().toEpochMilli());
            if (expiry > now.toEpochMilli()) {
                keys.add(matchKey(match.challengeId()));
                args.add(Long.toString(expiry));
            }
        }
        redis.execute(REFRESH, keys, args.toArray());
    }

    private static String versionedOffset(Checkpoint checkpoint) {
        Instant recorded = checkpoint.recordedAt();
        long micros = recorded.getEpochSecond() * 1_000_000 + recorded.getNano() / 1_000;
        return String.format(Locale.ROOT, "%020d:%d", micros, checkpoint.offset());
    }

    static String matchKey(UUID id) {
        return PREFIX + "match:" + id;
    }

    private static DefaultRedisScript<Long> script() {
        var script = new DefaultRedisScript<Long>();
        script.setLocation(new ClassPathResource("redis/telegram-poll-cache.lua"));
        script.setResultType(Long.class);
        return script;
    }

    @PreDestroy
    void shutdown() {
        writes.shutdownNow();
    }
}

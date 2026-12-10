package com.apexbank.modules.auth.application.otp;

import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.shared.redis.RedisStringStore;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
@Slf4j
class OtpActiveCache {

    private static final String KEY_PREFIX =
            "apexbank:otp:active:";

    private final RedisStringStore redisStringStore;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;

    OtpActiveCache(
            RedisStringStore redisStringStore,
            HmacOtpCodeHasher hasher,
            Clock clock
    ) {
        this.redisStringStore = redisStringStore;
        this.hasher = hasher;
        this.clock = clock;
    }

    // Cache publication

    void publish(Snapshot snapshot) {
        requireOutsideTransaction();

        long remainingMillis = Duration.between(
                clock.instant(),
                snapshot.expiresAt()
        ).toMillis();

        if (remainingMillis <= 0) {
            return;
        }

        String value = snapshot.lastCodeIssuedAt()
                + "|" + snapshot.codeHash();

        try {
            redisStringStore.set(
                    key(snapshot.reference()),
                    value,
                    Duration.ofMillis(remainingMillis)
            );

        } catch (DataAccessException exception) {
            log.atWarn()
                    .addKeyValue("event", "OTP_CACHE_PUBLICATION_FAILED")
                    .addKeyValue("operation", "OTP_CACHE_PUBLICATION")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "OTP_CACHE_UNAVAILABLE")
                    .log("OTP cache publication failed");
        }
    }

    // Cached cryptographic evaluation

    Optional<CachedMatch> evaluate(
            UUID reference,
            OtpPurpose purpose,
            String code
    ) {
        requireOutsideTransaction();

        Optional<String> cached;

        try {
            cached = redisStringStore.get(key(reference));

        } catch (DataAccessException exception) {
            log.atWarn()
                    .addKeyValue("event", "OTP_CACHE_LOOKUP_FAILED")
                    .addKeyValue("operation", "OTP_CACHE_LOOKUP")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "OTP_CACHE_UNAVAILABLE")
                    .log("OTP cache lookup failed");
            return Optional.empty();
        }

        if (cached.isEmpty()) {
            log.atDebug()
                    .addKeyValue("event", "OTP_CACHE_MISS")
                    .addKeyValue("operation", "OTP_CACHE_LOOKUP")
                    .addKeyValue("outcome", "MISS")
                    .log("OTP cache entry not available");
            return Optional.empty();
        }

        String[] parts = cached.get().split("\\|", -1);

        if (parts.length != 2
                || !parts[1].matches("[0-9a-f]{64}")) {
            return Optional.empty();
        }

        Instant lastCodeIssuedAt;

        try {
            lastCodeIssuedAt = Instant.parse(parts[0]);

        } catch (DateTimeParseException exception) {
            return Optional.empty();
        }

        String codeHash = parts[1];

        boolean matches = hasher.matches(
                reference,
                purpose,
                code,
                codeHash
        );

        return Optional.of(new CachedMatch(
                lastCodeIssuedAt,
                codeHash,
                matches
        ));
    }

    // Cache invalidation

    void invalidate(UUID reference) {
        requireOutsideTransaction();

        try {
            redisStringStore.delete(key(reference));

        } catch (DataAccessException exception) {
            log.atWarn()
                    .addKeyValue("event", "OTP_CACHE_INVALIDATION_FAILED")
                    .addKeyValue("operation", "OTP_CACHE_INVALIDATION")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "OTP_CACHE_UNAVAILABLE")
                    .log("OTP cache invalidation failed");
        }
    }

    private static String key(UUID reference) {
        return KEY_PREFIX + reference;
    }

    private static void requireOutsideTransaction() {
        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {
            throw new IllegalTransactionStateException(
                    "OTP cache operations require no active transaction"
            );
        }
    }

    // Immutable cache data captured in the transaction

    record Snapshot(
            UUID reference,
            Instant lastCodeIssuedAt,
            Instant expiresAt,
            String codeHash
    ) {
        static Snapshot from(OtpChallenge challenge) {
            return new Snapshot(
                    challenge.getChallengeReference(),
                    challenge.getLastCodeIssuedAt(),
                    challenge.getExpiresAt(),
                    challenge.getCodeHash()
            );
        }

        @Override
        public String toString() {
            return "Snapshot[REDACTED]";
        }
    }

    // Advisory verification result

    record CachedMatch(
            Instant lastCodeIssuedAt,
            String codeHash,
            boolean matches
    ) {
        boolean appliesTo(OtpChallenge challenge) {
            return lastCodeIssuedAt.equals(
                    challenge.getLastCodeIssuedAt()
            ) && codeHash.equals(challenge.getCodeHash());
        }

        @Override
        public String toString() {
            return "CachedMatch[REDACTED]";
        }
    }
}

package com.apexbank.modules.customer.application.photo;

import com.apexbank.modules.customer.application.photo.PhonePhotoEligibility.Mapping;
import com.apexbank.shared.redis.RedisStringStore;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
@RequiredArgsConstructor
class ProfilePhotoGrantStore {
    private static final Duration LIFETIME = Duration.ofSeconds(300);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final String PREFIX = "profile-photo:view:";

    private final RedisStringStore redis;
    private final JsonMapper json;
    private final Clock clock;

    Optional<Display> issue(UUID viewer, UUID subject, UUID revision, Mapping phone) {
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        var expiry = clock.instant().plus(LIFETIME);
        var grant = new Grant(viewer, subject, revision, phone == null ? Purpose.SELF : Purpose.PHONE, phone, expiry);
        try {
            redis.set(key(secret), json.writeValueAsString(grant), LIFETIME);
            return Optional.of(new Display(ENCODER.encodeToString(secret), expiry));
        } catch (DataAccessException | JacksonException unavailable) {
            return Optional.empty();
        }
    }

    Optional<Grant> resolve(String token, UUID viewer) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return Optional.empty();
        }
        byte[] secret = DECODER.decode(token);
        if (secret.length != 32 || !ENCODER.encodeToString(secret).equals(token)) {
            return Optional.empty();
        }
        try {
            return redis.get(key(secret)).map(jsonValue -> json.readValue(jsonValue, Grant.class))
                    .filter(grant -> grant.viewer().equals(viewer) && clock.instant().isBefore(grant.expiresAt()));
        } catch (DataAccessException | JacksonException unavailable) {
            return Optional.empty();
        }
    }

    boolean current(Grant grant) {
        return clock.instant().isBefore(grant.expiresAt());
    }

    private static String key(byte[] secret) {
        return PREFIX + ProfilePhotoImages.sha256(secret);
    }

    enum Purpose { SELF, PHONE }

    record Grant(UUID viewer, UUID subject, UUID revision, Purpose purpose, Mapping phone, Instant expiresAt) {
        Grant {
            Objects.requireNonNull(viewer);
            Objects.requireNonNull(subject);
            Objects.requireNonNull(revision);
            Objects.requireNonNull(expiresAt);
            Objects.requireNonNull(purpose);
            if ((purpose == Purpose.PHONE) != (phone != null)) {
                throw new IllegalArgumentException("Invalid profile photo grant");
            }
        }

        @Override
        public String toString() {
            return "ProfilePhotoGrant[REDACTED]";
        }
    }

    record Display(String token, Instant expiresAt) {
        @Override
        public String toString() {
            return "ProfilePhotoDisplay[REDACTED]";
        }
    }
}

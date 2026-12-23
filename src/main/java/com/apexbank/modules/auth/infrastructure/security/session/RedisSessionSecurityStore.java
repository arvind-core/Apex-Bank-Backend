package com.apexbank.modules.auth.infrastructure.security.session;

import com.apexbank.modules.auth.application.session.SessionSecurityStore;
import com.apexbank.shared.exception.ApexBankException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;

@Slf4j
final class RedisSessionSecurityStore implements SessionSecurityStore {
    private static final String PREFIX = "apexbank:auth:session:v1:";
    private static final DefaultRedisScript<Long> ADMISSION = script("redis/otp-rate-limit.lua");
    private static final DefaultRedisScript<Long> STATE = script("redis/refresh-token-state.lua");

    private final StringRedisTemplate redis;
    private final SecretKey rateLimitKey;
    private final String maximum;
    private final String windowMillis;

    RedisSessionSecurityStore(StringRedisTemplate redis, SecretKey rateLimitKey, int maximum, Duration window) {
        this.redis = redis;
        this.rateLimitKey = rateLimitKey;
        this.maximum = Integer.toString(maximum);
        this.windowMillis = Long.toString(window.toMillis());
    }

    @Override
    public void admit(String trustedClientIp) {
        if (!execute(ADMISSION, admissionKey(trustedClientIp), maximum, windowMillis)) {
            throw new ApexBankException("RATE_LIMIT_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS,
                    "Too many session requests.");
        }
    }

    @Override
    public boolean claimRotation(UUID tokenId, Instant expiresAt) {
        return execute(STATE, PREFIX + "token:" + tokenId, "used", Long.toString(expiresAt.toEpochMilli()));
    }

    @Override
    public boolean revoke(UUID tokenId, Instant expiresAt) {
        return execute(STATE, PREFIX + "token:" + tokenId, "revoked", Long.toString(expiresAt.toEpochMilli()));
    }

    @Override
    public boolean isBlocked(UUID tokenId) {
        try {
            Boolean blocked = redis.hasKey(PREFIX + "token:" + tokenId);
            if (blocked != null) {
                return blocked;
            }
        } catch (DataAccessException | IllegalStateException failure) {
            throw unavailable();
        }
        throw unavailable();
    }

    private boolean execute(DefaultRedisScript<Long> script, String key, String... arguments) {
        Long result;
        try {
            result = redis.execute(script, List.of(key), (Object[]) arguments);
        } catch (DataAccessException | IllegalStateException unavailable) {
            throw unavailable();
        }
        if (Long.valueOf(1L).equals(result)) {
            return true;
        }
        if (Long.valueOf(0L).equals(result)) {
            return false;
        }
        throw unavailable();
    }

    private String admissionKey(String ip) {
        if (ip == null || ip.length() > 64 || ip.contains("%")) {
            throw unavailable();
        }
        try {
            var address = InetAddress.ofLiteral(ip);
            if (address.isAnyLocalAddress() || address.isMulticastAddress()) {
                throw unavailable();
            }
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(rateLimitKey);
            String scope = PREFIX + "admission:";
            byte[] digest = mac.doFinal((scope + "\0" + address.getHostAddress()).getBytes(StandardCharsets.UTF_8));
            return scope + HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException | IllegalArgumentException unavailable) {
            throw unavailable();
        }
    }

    private static ApexBankException unavailable() {
        log.atWarn().addKeyValue("event", "SESSION_ENFORCEMENT_UNAVAILABLE")
                .addKeyValue("outcome", "FAILED").log("Session enforcement temporarily unavailable");
        return new ApexBankException("SESSION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Session functionality is temporarily unavailable.");
    }

    private static DefaultRedisScript<Long> script(String path) {
        var script = new DefaultRedisScript<Long>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(Long.class);
        return script;
    }
}

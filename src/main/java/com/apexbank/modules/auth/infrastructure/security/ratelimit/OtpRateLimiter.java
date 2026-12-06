package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import com.apexbank.shared.exception.ApexBankException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class OtpRateLimiter {

    public enum Scope {
        ISSUE_IDENTITY,
        ISSUE_IP,
        VERIFY_CHALLENGE,
        VERIFY_IDENTITY,
        VERIFY_IP,
        RESEND_CHALLENGE,
        RESEND_IDENTITY,
        RESEND_IP,
        PUBLIC_RECOVERY_IDENTITY,
        PUBLIC_RECOVERY_IP
    }

    public record Counter(
            Scope scope,
            String canonicalIdentifier
    ) {
        @Override
        public String toString() {
            return "Counter[REDACTED]";
        }
    }

    private static final DefaultRedisScript<Long> SCRIPT = createScript();

    private final StringRedisTemplate redisTemplate;
    private final OtpRateLimitProperties properties;
    private final OtpRateLimitKeyFactory keyFactory;

    OtpRateLimiter(
            StringRedisTemplate redisTemplate,
            OtpRateLimitProperties properties,
            OtpRateLimitKeyFactory keyFactory
    ) {
        this.redisTemplate = redisTemplate;
        this.properties = properties;
        this.keyFactory = keyFactory;
    }

    public String recoveryIdentityDigest(
            String canonicalIdentifier
    ) {
        return keyFactory.recoveryIdentityDigest(
                canonicalIdentifier
        );
    }

    public void enforce(List<Counter> counters) {

        requireStandaloneExecution();

        if (counters == null
                || counters.isEmpty()
                || counters.size() > Scope.values().length) {
            throw new IllegalArgumentException(
                    "Invalid OTP rate-limit counter collection"
            );
        }

        List<String> keys = new ArrayList<>();
        List<String> arguments = new ArrayList<>();
        Set<String> uniqueKeys = new HashSet<>();

        for (Counter counter : counters) {

            if (counter == null || counter.scope() == null) {
                throw new IllegalArgumentException(
                        "Invalid OTP rate-limit counter"
                );
            }

            String key = keyFactory.key(
                    counter.scope(),
                    counter.canonicalIdentifier()
            );

            if (!uniqueKeys.add(key)) {
                throw new IllegalArgumentException(
                        "Duplicate OTP rate-limit counter"
                );
            }

            OtpRateLimitProperties.Rule rule =
                    properties.rule(counter.scope());

            keys.add(key);

            arguments.add(
                    Integer.toString(rule.maxRequests())
            );

            arguments.add(
                    Long.toString(rule.window().toMillis())
            );
        }

        Long result;

        try {
            result = redisTemplate.execute(
                    SCRIPT,
                    keys,
                    arguments.toArray()
            );

        } catch (DataAccessException | IllegalStateException exception) {
            throw unavailable();
        }

        if (Long.valueOf(1L).equals(result)) {
            return;
        }

        if (Long.valueOf(0L).equals(result)) {
            throw new ApexBankException(
                    "RATE_LIMIT_EXCEEDED",
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Too many requests. Please try again later."
            );
        }

        throw unavailable();
    }

    private static void requireStandaloneExecution() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "OTP rate limiting must execute outside "
                            + "an active transaction"
            );
        }
    }

    private static DefaultRedisScript<Long> createScript() {

        DefaultRedisScript<Long> script =
                new DefaultRedisScript<>();

        script.setLocation(
                new ClassPathResource(
                        "redis/otp-rate-limit.lua")
        );

        script.setResultType(Long.class);

        return script;
    }

    private static ApexBankException unavailable() {
        return new ApexBankException(
                "OTP_RATE_LIMIT_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "OTP functionality is temporarily unavailable."
        );
    }
}

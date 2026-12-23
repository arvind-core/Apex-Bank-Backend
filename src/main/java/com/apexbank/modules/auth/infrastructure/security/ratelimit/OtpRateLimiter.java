package com.apexbank.modules.auth.infrastructure.security.ratelimit;

import lombok.extern.slf4j.Slf4j;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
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
        PUBLIC_RECOVERY_IP,
        PROTECTED_SUBMISSION_IP,
        PROTECTED_SUBMISSION_IDENTITY,
        INVITATION_ACCEPT_IP,
        INVITATION_ACCEPT_REFERENCE;

        boolean employeeOnly() {
            return switch (this) {
                case PROTECTED_SUBMISSION_IP, PROTECTED_SUBMISSION_IDENTITY, INVITATION_ACCEPT_IP,
                        INVITATION_ACCEPT_REFERENCE -> true;
                default -> false;
            };
        }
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

    private static final DefaultRedisScript<Long> SCRIPT = createScript("redis/otp-rate-limit.lua");
    private static final DefaultRedisScript<Long> CARD_REVEAL_SCRIPT = createScript("redis/card-reveal-rate-limit.lua");

    private final StringRedisTemplate redisTemplate;
    private final OtpRateLimitProperties properties;
    private final OtpRateLimitKeyFactory keyFactory;
    private final EmployeeRules employeeRules;

    public record EmployeeRules(Map<Scope, OtpRateLimitProperties.Rule> limits) {
        public EmployeeRules {
            limits = Map.copyOf(limits);
        }
    }

    OtpRateLimiter(
            StringRedisTemplate redisTemplate,
            OtpRateLimitProperties properties,
            OtpRateLimitKeyFactory keyFactory
    ) {
        this(redisTemplate, properties, keyFactory, null);
    }

    OtpRateLimiter(StringRedisTemplate redisTemplate, OtpRateLimitProperties properties,
                   OtpRateLimitKeyFactory keyFactory, EmployeeRules employeeRules) {
        this.employeeRules = employeeRules;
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
        enforce(counters, false);
    }

    /** Charges the applicable global and protected counters in the same Redis operation. */
    public void enforceEmployee(List<Counter> counters) {
        enforce(counters, true);
    }

    private void enforce(List<Counter> counters, boolean employee) {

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

        if (employee && employeeRules == null) {
            throw unavailable(counters);
        }
        for (Counter counter : counters) {

            if (counter == null || counter.scope() == null) {
                throw new IllegalArgumentException(
                        "Invalid OTP rate-limit counter"
                );
            }

            var scope = counter.scope();
            if (scope.employeeOnly() && !employee) {
                throw new IllegalArgumentException("Protected rate-limit scope requires an employee policy");
            }
            String key = keyFactory.key(scope, counter.canonicalIdentifier());
            if (!uniqueKeys.add(key)) {
                throw new IllegalArgumentException("Duplicate OTP rate-limit counter");
            }
            if (!scope.employeeOnly()) {
                addRule(keys, arguments, key, properties.rule(scope));
            }
            if (employee) {
                var protectedRule = employeeRules.limits().get(counter.scope());
                if (protectedRule == null) {
                    throw unavailable(counters);
                }
                addRule(keys, arguments, keyFactory.key(counter.scope(), counter.canonicalIdentifier(), true),
                        protectedRule);
            }
        }

        Long result;

        try {
            result = redisTemplate.execute(
                    SCRIPT,
                    keys,
                    arguments.toArray()
            );

        } catch (DataAccessException | IllegalStateException exception) {
            throw unavailable(counters);
        }

        if (Long.valueOf(1L).equals(result)) {
            return;
        }

        if (Long.valueOf(0L).equals(result)) {
            log.atWarn()
                    .addKeyValue("event", "OTP_RATE_LIMIT_REJECTED")
                    .addKeyValue("operation", "OTP_RATE_LIMIT")
                    .addKeyValue("outcome", "REJECTED")
                    .addKeyValue("errorCode", "RATE_LIMIT_EXCEEDED")
                    .addKeyValue("scopeCount", counters.size())
                    .log("OTP rate limit exceeded");
            throw new ApexBankException(
                    "RATE_LIMIT_EXCEEDED",
                    HttpStatus.TOO_MANY_REQUESTS,
                    "Too many requests. Please try again later."
            );
        }

        throw unavailable(counters);
    }

    /** The caller serializes PIN checks for this owner with the authoritative user-account lock. */
    public boolean allowsUpiPinAttempt(UUID owner, OtpRateLimitProperties.Rule rule) {
        return upiPinCounter(owner, rule, "CHECK") == 1L;
    }

    /** Charges one failed PIN check and reports if that failure starts a temporary block. */
    public boolean recordUpiPinFailure(UUID owner, OtpRateLimitProperties.Rule rule) {
        return upiPinCounter(owner, rule, "FAILURE") != 1L;
    }

    /** Charge only new attempts while the caller holds the authoritative customer lock. */
    public void enforceCardRevealInitiation(UUID customer, UUID newChallengeReference) {
        Long result;
        try {
            result = redisTemplate.execute(CARD_REVEAL_SCRIPT, List.of(keyFactory.cardRevealKey(customer)),
                    newChallengeReference.toString());
        } catch (DataAccessException | IllegalStateException unavailable) {
            throw cardRevealLimiterUnavailable();
        }
        if (Long.valueOf(0L).equals(result)) {
            throw new ApexBankException("RATE_LIMIT_EXCEEDED", HttpStatus.TOO_MANY_REQUESTS,
                    "Too many requests. Please try again later.");
        }
        if (!Long.valueOf(1L).equals(result)) {
            throw cardRevealLimiterUnavailable();
        }
    }

    private static ApexBankException cardRevealLimiterUnavailable() {
        return new ApexBankException("CARD_REVEAL_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Card revelation is temporarily unavailable.");
    }

    private long upiPinCounter(UUID owner, OtpRateLimitProperties.Rule rule, String mode) {
        try {
            Long result = redisTemplate.execute(SCRIPT, List.of(keyFactory.upiPinKey(owner)),
                    Integer.toString(rule.maxRequests()), Long.toString(rule.window().toMillis()), mode);
            if (result != null && (result == 0L || result == 1L || ("FAILURE".equals(mode) && result == 2L))) {
                return result;
            }
        } catch (DataAccessException | IllegalStateException failure) {
            // A missing or unavailable Redis result cannot authorize a PIN check.
        }
        throw new ApexBankException("UPI_PIN_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "UPI PIN verification is temporarily unavailable.");
    }

    private static void addRule(List<String> keys, List<String> arguments, String key,
                                OtpRateLimitProperties.Rule rule) {
        keys.add(key);
        arguments.add(Integer.toString(rule.maxRequests()));
        arguments.add(Long.toString(rule.window().toMillis()));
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

    private static DefaultRedisScript<Long> createScript(String resource) {

        DefaultRedisScript<Long> script =
                new DefaultRedisScript<>();

        script.setLocation(
                new ClassPathResource(resource)
        );

        script.setResultType(Long.class);

        return script;
    }

    private static ApexBankException unavailable(List<Counter> counters) {
        log.atError()
                .addKeyValue("event", "OTP_RATE_LIMIT_UNAVAILABLE")
                .addKeyValue("operation", "OTP_RATE_LIMIT")
                .addKeyValue("outcome", "FAILED")
                .addKeyValue("errorCode", "OTP_RATE_LIMIT_UNAVAILABLE")
                .addKeyValue("scopeCount", counters.size())
                .log("OTP rate limiter unavailable");
        return new ApexBankException(
                "OTP_RATE_LIMIT_UNAVAILABLE",
                HttpStatus.SERVICE_UNAVAILABLE,
                "OTP functionality is temporarily unavailable."
        );
    }
}

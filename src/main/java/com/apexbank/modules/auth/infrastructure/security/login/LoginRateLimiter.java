package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.application.login.LoginAbuseProtection;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.security.login.LoginRateLimitKeyFactory.Scope;
import com.apexbank.shared.exception.ApexBankException;

import lombok.extern.slf4j.Slf4j;

import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Slf4j
final class LoginRateLimiter implements LoginAbuseProtection {

    private static final DefaultRedisScript<Long> SCRIPT =
            createScript();

    private static final int MAX_IP_LENGTH = 64;

    private static final int MAX_LOGIN_ID_LENGTH = 64;

    private static final long COMPLETED = 1L;

    private static final long EXHAUSTED = 0L;

    private static final long BLOCKED = 2L;

    private static final long STALE_RESERVATION = -2L;

    private final StringRedisTemplate redisTemplate;

    private final LoginRateLimitProperties properties;

    private final LoginRateLimitKeyFactory keyFactory;

    private final LoginRateLimitProperties employeeProperties;

    LoginRateLimiter(
            StringRedisTemplate redisTemplate,
            LoginRateLimitProperties properties,
            LoginRateLimitKeyFactory keyFactory
    ) {
        this(redisTemplate, properties, keyFactory, null);
    }

    LoginRateLimiter(StringRedisTemplate redisTemplate, LoginRateLimitProperties properties,
                     LoginRateLimitKeyFactory keyFactory, LoginRateLimitProperties employeeProperties) {

        this.employeeProperties = employeeProperties;
        this.redisTemplate =
                Objects.requireNonNull(redisTemplate);

        this.properties =
                Objects.requireNonNull(properties);

        this.keyFactory =
                Objects.requireNonNull(keyFactory);
    }

    @Override
    public Reservation admit(
            String normalizedLoginId,
            String trustedClientIp
    ) {
        return admit(normalizedLoginId, trustedClientIp, false);
    }

    @Override
    public Reservation admitEmployee(String normalizedLoginId, String trustedClientIp) {
        if (employeeProperties == null) {
            throw unavailable("ADMISSION", "EMPLOYEE_POLICY_DISABLED");
        }
        return admit(normalizedLoginId, trustedClientIp, true);
    }

    private Reservation admit(String normalizedLoginId, String trustedClientIp, boolean employee) {

        requireStandaloneExecution();

        requireNormalizedLoginId(normalizedLoginId);

        String canonicalIp =
                canonicalizeIp(trustedClientIp);

        List<String> keys;

        try {

            var globalKeys = createKeys(normalizedLoginId, canonicalIp, false);
            if (employee) {
                var combined = new ArrayList<>(globalKeys);
                combined.addAll(createKeys(normalizedLoginId, canonicalIp, true));
                keys = List.copyOf(combined);
            } else {
                keys = globalKeys;
            }

        } catch (IllegalStateException exception) {

            throw unavailable(
                    "ADMISSION",
                    "KEY_DERIVATION_FAILED"
            );
        }

        Long result = execute(
                keys,
                "ADMIT",
                "ADMISSION", employee
        );

        if (Long.valueOf(COMPLETED).equals(result)) {

            return new RedisReservation(
                    this,
                    keys,
                    employee
            );
        }

        if (Long.valueOf(EXHAUSTED).equals(result)) {

            throw rateLimitExceeded();
        }

        if (Long.valueOf(BLOCKED).equals(result)) {

            throw temporarilyBlocked();
        }

        throw unavailable(
                "ADMISSION",
                "INVALID_REDIS_RESULT"
        );
    }

    @Override
    public void settle(
            Reservation reservation,
            Outcome outcome
    ) {

        requireStandaloneExecution();

        if (!(reservation instanceof RedisReservation handle)
                || handle.issuer() != this
                || outcome == null) {

            throw new IllegalArgumentException(
                    "Invalid login attempt settlement"
            );
        }

        String operation = switch (outcome) {

            case CREDENTIALS_ACCEPTED -> "SUCCESS";

            case CREDENTIALS_REJECTED -> "FAILURE";
        };

        Long result = execute(
                handle.keys(),
                operation,
                "SETTLEMENT", handle.employee()
        );

        if (Long.valueOf(COMPLETED).equals(result)) {

            return;
        }

        if (Long.valueOf(STALE_RESERVATION).equals(result)) {

            throw unavailable(
                    "SETTLEMENT",
                    "STALE_RESERVATION"
            );
        }

        throw unavailable(
                "SETTLEMENT",
                "INVALID_REDIS_RESULT"
        );
    }

    private List<String> createKeys(
            String normalizedLoginId,
            String canonicalIp,
            boolean employee
    ) {

        return List.of(

                keyFactory.key(
                        Scope.REQUEST_IP,
                        canonicalIp, employee
                ),

                keyFactory.key(
                        Scope.REQUEST_IDENTITY,
                        normalizedLoginId, employee
                ),

                keyFactory.key(
                        Scope.FAILURE_IP,
                        canonicalIp, employee
                ),

                keyFactory.key(
                        Scope.FAILURE_IDENTITY,
                        normalizedLoginId, employee
                ),

                keyFactory.key(
                        Scope.BLOCK_IP,
                        canonicalIp, employee
                ),

                keyFactory.key(
                        Scope.BLOCK_IDENTITY,
                        normalizedLoginId, employee
                ),

                keyFactory.key(
                        Scope.RESERVATION,
                        UUID.randomUUID().toString(), employee
                )
        );
    }

    private Long execute(List<String> keys, String operation, String phase, boolean employee) {
        var arguments = new ArrayList<String>();
        arguments.add(operation);
        addRules(arguments, properties);
        if (employee) {
            addRules(arguments, employeeProperties);
        }

        try {
            return redisTemplate.execute(SCRIPT, keys, arguments.toArray());
        } catch (DataAccessException | IllegalStateException exception) {
            throw unavailable(phase, "REDIS_EXECUTION_FAILED");
        }
    }

    private static void addRules(List<String> arguments, LoginRateLimitProperties policy) {
        arguments.add(threshold(policy.requestIp()));
        arguments.add(window(policy.requestIp()));
        arguments.add(threshold(policy.requestIdentity()));
        arguments.add(window(policy.requestIdentity()));
        arguments.add(threshold(policy.failureIp()));
        arguments.add(window(policy.failureIp()));
        arguments.add(threshold(policy.failureIdentity()));
        arguments.add(window(policy.failureIdentity()));
        arguments.add(Long.toString(policy.blockDuration().toMillis()));
    }

    private static String threshold(
            LoginRateLimitProperties.Rule rule
    ) {

        return Integer.toString(rule.maxAttempts());
    }

    private static String window(
            LoginRateLimitProperties.Rule rule
    ) {

        return Long.toString(rule.window().toMillis());
    }

    private static void requireNormalizedLoginId(
            String loginId
    ) {

        if (loginId == null
                || loginId.length() > MAX_LOGIN_ID_LENGTH
                || !loginId.equals(
                UserAccount.normalizeLoginId(loginId)
        )) {

            throw new IllegalArgumentException(
                    "Normalized login identifier required"
            );
        }
    }

    private static String canonicalizeIp(
            String trustedClientIp
    ) {

        if (trustedClientIp == null
                || trustedClientIp.isBlank()
                || trustedClientIp.length() > MAX_IP_LENGTH
                || trustedClientIp.contains("%")) {

            throw unavailable(
                    "ADMISSION",
                    "INVALID_TRUSTED_CLIENT_IP"
            );
        }

        InetAddress address;

        try {

            address = InetAddress.ofLiteral(
                    trustedClientIp
            );

        } catch (IllegalArgumentException exception) {

            throw unavailable(
                    "ADMISSION",
                    "INVALID_TRUSTED_CLIENT_IP"
            );
        }

        if (address.isAnyLocalAddress()
                || address.isMulticastAddress()) {

            throw unavailable(
                    "ADMISSION",
                    "INVALID_TRUSTED_CLIENT_IP"
            );
        }

        return address.getHostAddress();
    }

    private static void requireStandaloneExecution() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()

                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "Login abuse protection must execute "
                            + "outside an active transaction"
            );
        }
    }

    private static DefaultRedisScript<Long> createScript() {

        DefaultRedisScript<Long> script =
                new DefaultRedisScript<>();

        script.setLocation(
                new ClassPathResource(
                        "redis/login-rate-limit.lua"
                )
        );

        script.setResultType(Long.class);

        return script;
    }

    private static ApexBankException rateLimitExceeded() {

        log.atWarn()
                .addKeyValue(
                        "event",
                        "LOGIN_RATE_LIMIT_REJECTED"
                )
                .addKeyValue(
                        "operation",
                        "LOGIN_RATE_LIMIT"
                )
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue(
                        "errorCode",
                        "RATE_LIMIT_EXCEEDED"
                )
                .log("Login rate limit exceeded");

        return new ApexBankException(

                "RATE_LIMIT_EXCEEDED",

                HttpStatus.TOO_MANY_REQUESTS,

                "Too many requests. Please try again later."
        );
    }

    private static ApexBankException temporarilyBlocked() {

        log.atWarn()
                .addKeyValue(
                        "event",
                        "LOGIN_TEMPORARILY_BLOCKED"
                )
                .addKeyValue(
                        "operation",
                        "LOGIN_RATE_LIMIT"
                )
                .addKeyValue("outcome", "REJECTED")
                .addKeyValue(
                        "errorCode",
                        "AUTHENTICATION_TEMPORARILY_BLOCKED"
                )
                .log("Login temporarily blocked");

        return new ApexBankException(

                "AUTHENTICATION_TEMPORARILY_BLOCKED",

                HttpStatus.TOO_MANY_REQUESTS,

                "Authentication is temporarily blocked. "
                        + "Please try again later."
        );
    }

    private static ApexBankException unavailable(
            String phase,
            String reason
    ) {

        log.atError()
                .addKeyValue(
                        "event",
                        "LOGIN_RATE_LIMIT_UNAVAILABLE"
                )
                .addKeyValue(
                        "operation",
                        "LOGIN_RATE_LIMIT"
                )
                .addKeyValue("outcome", "FAILED")
                .addKeyValue("phase", phase)
                .addKeyValue("reason", reason)
                .addKeyValue(
                        "errorCode",
                        "LOGIN_RATE_LIMIT_UNAVAILABLE"
                )
                .log("Login abuse protection unavailable");

        return new ApexBankException(

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE,

                "Authentication is temporarily unavailable."
        );
    }

    private record RedisReservation(

            LoginRateLimiter issuer,

            List<String> keys,

            boolean employee

    ) implements Reservation {

        @Override
        public String toString() {

            return "LoginReservation[REDACTED]";
        }
    }
}

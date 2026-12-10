package com.apexbank.modules.auth.infrastructure.security.login;

import com.apexbank.modules.auth.application.login.LoginAbuseProtection.Outcome;
import com.apexbank.shared.exception.ApexBankException;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.slf4j.LoggerFactory;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LoginRateLimiterTest {

    private static final String IDENTITY =
            "private-customer@example.com";

    private static final String IP =
            "192.0.2.123";

    private static final String SENSITIVE_PROVIDER_MESSAGE =
            "private-redis-provider-diagnostic";

    private final StringRedisTemplate redisTemplate =
            mock(StringRedisTemplate.class);

    private final LoginRateLimitKeyFactory keyFactory =
            new LoginRateLimitKeyFactory(
                    testSecret()
            );

    private final LoginRateLimiter limiter =
            new LoginRateLimiter(
                    redisTemplate,
                    testProperties(),
                    keyFactory
            );

    @Test
    void disabledEmployeePolicyCannotFallBackToGlobalAdmission() {
        assertThatThrownBy(() -> limiter.admitEmployee(IDENTITY, IP))
                .isInstanceOfSatisfying(ApexBankException.class, failure ->
                        assertThat(failure.getErrorCode()).isEqualTo("LOGIN_RATE_LIMIT_UNAVAILABLE"));
        verifyNoInteractions(redisTemplate);
    }

    @Test
    void logsAndExceptionsNeverExposeSensitiveInputs() {

        Logger logger = (Logger)
                LoggerFactory.getLogger(
                        LoginRateLimiter.class
                );

        Level previousLevel = logger.getLevel();

        ListAppender<ILoggingEvent> capture =
                new ListAppender<>();

        capture.setContext(
                logger.getLoggerContext()
        );

        capture.start();

        logger.addAppender(capture);
        logger.setLevel(Level.INFO);

        String sensitiveRedisKey = keyFactory.key(
                LoginRateLimitKeyFactory.Scope.REQUEST_IDENTITY,
                IDENTITY
        );

        String providerMessage =
                SENSITIVE_PROVIDER_MESSAGE
                        + " "
                        + IDENTITY
                        + " "
                        + IP
                        + " "
                        + sensitiveRedisKey;

        try {

            when(redisTemplate.execute(

                    org.mockito.ArgumentMatchers
                            .<RedisScript<Long>>any(),

                    anyList(),

                    any(Object[].class)

            ))
                    .thenReturn(0L, 2L)

                    .thenThrow(
                            new DataAccessResourceFailureException(
                                    providerMessage
                            )
                    )

                    .thenReturn(1L)

                    .thenThrow(
                            new DataAccessResourceFailureException(
                                    providerMessage
                            )
                    );

            assertError(

                    () -> limiter.admit(IDENTITY, IP),

                    "RATE_LIMIT_EXCEEDED",

                    HttpStatus.TOO_MANY_REQUESTS
            );

            assertError(

                    () -> limiter.admit(IDENTITY, IP),

                    "AUTHENTICATION_TEMPORARILY_BLOCKED",

                    HttpStatus.TOO_MANY_REQUESTS
            );

            assertUnavailable(
                    () -> limiter.admit(IDENTITY, IP)
            );

            var reservation =
                    limiter.admit(IDENTITY, IP);

            assertThat(reservation.toString())
                    .isEqualTo(
                            "LoginReservation[REDACTED]"
                    );

            assertUnavailable(() ->
                    limiter.settle(
                            reservation,
                            Outcome.CREDENTIALS_ACCEPTED
                    )
            );

            assertThat(capture.list)
                    .hasSize(4);

            assertThat(
                    capture.list.stream()
                            .map(event ->
                                    event.getKeyValuePairs()
                                            .stream()
                                            .filter(pair ->
                                                    pair.key.equals(
                                                            "event"
                                                    ))
                                            .findFirst()
                                            .orElseThrow()
                                            .value
                            )
                            .toList()
            ).containsExactly(

                    "LOGIN_RATE_LIMIT_REJECTED",

                    "LOGIN_TEMPORARILY_BLOCKED",

                    "LOGIN_RATE_LIMIT_UNAVAILABLE",

                    "LOGIN_RATE_LIMIT_UNAVAILABLE"
            );

            for (ILoggingEvent event : capture.list) {

                assertThat(event.getThrowableProxy())
                        .isNull();

                String structuredFields =
                        event.getKeyValuePairs()
                                .stream()
                                .map(pair ->
                                        pair.key
                                                + "="
                                                + pair.value
                                )
                                .collect(
                                        Collectors.joining(",")
                                );

                assertThat(
                        event.getFormattedMessage()
                                + structuredFields
                )
                        .contains(
                                "event=",
                                "operation=LOGIN_RATE_LIMIT",
                                "outcome=",
                                "errorCode="
                        )
                        .doesNotContain(

                                IDENTITY,

                                IP,

                                sensitiveRedisKey,

                                SENSITIVE_PROVIDER_MESSAGE,

                                "apexbank:auth:login:rl:",

                                Base64.getEncoder()
                                        .encodeToString(
                                                testSecret()
                                        )
                        );
            }

            assertThat(capture.list.get(0).getLevel())
                    .isEqualTo(Level.WARN);

            assertThat(capture.list.get(1).getLevel())
                    .isEqualTo(Level.WARN);

            assertThat(capture.list.get(2).getLevel())
                    .isEqualTo(Level.ERROR);

            assertThat(capture.list.get(3).getLevel())
                    .isEqualTo(Level.ERROR);

        } finally {

            logger.detachAppender(capture);

            capture.stop();

            logger.setLevel(previousLevel);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(longs = {
            -1L,
            -2L,
            3L,
            Long.MAX_VALUE
    })
    void unexpectedRedisResultsFailClosed(
            Long result
    ) {

        when(redisTemplate.execute(

                org.mockito.ArgumentMatchers
                        .<RedisScript<Long>>any(),

                anyList(),

                any(Object[].class)

        )).thenReturn(
                result,
                1L,
                result
        );

        assertUnavailable(
                () -> limiter.admit(IDENTITY, IP)
        );

        var reservation =
                limiter.admit(IDENTITY, IP);

        assertUnavailable(() ->
                limiter.settle(
                        reservation,
                        Outcome.CREDENTIALS_ACCEPTED
                )
        );
    }

    @Test
    void rejectsActiveTransactionSynchronizationWithoutRedisAccess() {

        when(redisTemplate.execute(

                org.mockito.ArgumentMatchers
                        .<RedisScript<Long>>any(),

                anyList(),

                any(Object[].class)

        )).thenReturn(1L);

        var reservation =
                limiter.admit(IDENTITY, IP);

        clearInvocations(redisTemplate);

        TransactionSynchronizationManager
                .initSynchronization();

        try {

            assertThat(
                    TransactionSynchronizationManager
                            .isActualTransactionActive()
            ).isFalse();

            assertThatThrownBy(() ->
                    limiter.admit(IDENTITY, IP))
                    .isInstanceOf(
                            IllegalTransactionStateException.class
                    );

            assertThatThrownBy(() ->
                    limiter.settle(
                            reservation,
                            Outcome.CREDENTIALS_ACCEPTED
                    ))
                    .isInstanceOf(
                            IllegalTransactionStateException.class
                    );

            verifyNoInteractions(redisTemplate);

        } finally {

            TransactionSynchronizationManager
                    .clearSynchronization();
        }
    }

    private static void assertUnavailable(
            Runnable operation
    ) {

        assertError(

                operation,

                "LOGIN_RATE_LIMIT_UNAVAILABLE",

                HttpStatus.SERVICE_UNAVAILABLE
        );
    }

    private static void assertError(
            Runnable operation,
            String expectedCode,
            HttpStatus expectedStatus
    ) {

        assertThatThrownBy(operation::run)

                .isInstanceOfSatisfying(

                        ApexBankException.class,

                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(expectedCode);

                            assertThat(exception.getStatus())
                                    .isEqualTo(expectedStatus);

                            assertThat(exception.getCause())
                                    .isNull();

                            assertThat(exception.getDetails())
                                    .isNull();

                            assertThat(exception.getMessage())
                                    .doesNotContain(

                                            IDENTITY,

                                            IP,

                                            SENSITIVE_PROVIDER_MESSAGE,

                                            "apexbank:auth:login:rl:"
                                    );
                        }
                );
    }

    private static LoginRateLimitProperties testProperties() {

        return new LoginRateLimitProperties(

                Base64.getEncoder()
                        .encodeToString(testSecret()),

                new LoginRateLimitProperties.Rule(
                        30,
                        Duration.ofMinutes(5)
                ),

                new LoginRateLimitProperties.Rule(
                        10,
                        Duration.ofMinutes(4)
                ),

                new LoginRateLimitProperties.Rule(
                        15,
                        Duration.ofMinutes(10)
                ),

                new LoginRateLimitProperties.Rule(
                        5,
                        Duration.ofMinutes(8)
                ),

                Duration.ofMinutes(20)
        );
    }

    private static byte[] testSecret() {

        byte[] secret = new byte[32];

        Arrays.fill(secret, (byte) 7);

        return secret;
    }
}

package com.apexbank.shared.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.spi.FilterReply;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class SafeSecurityLogFilterTest {

    private final SafeSecurityLogFilter filter =
            new SafeSecurityLogFilter();

    @ParameterizedTest
    @MethodSource("sensitiveLibraryEvents")
    void deniesSensitiveLibraryEventsAtEveryLevel(
            String loggerName,
            Level level
    ) {

        assertThat(filter.decide(event(loggerName, level)))
                .isEqualTo(FilterReply.DENY);
    }

    private static Stream<Arguments> sensitiveLibraryEvents() {

        return Stream.of(
                "org.springframework.security.oauth2",
                "org.springframework.security.oauth2.jwt.NimbusJwtDecoder",
                "org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider",
                "org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter",
                "com.nimbusds",
                "com.nimbusds.jwt.SignedJWT",
                "com.nimbusds.jose.crypto.MACVerifier"
        ).flatMap(loggerName ->
                Stream.of(
                        Level.TRACE,
                        Level.DEBUG,
                        Level.INFO,
                        Level.WARN,
                        Level.ERROR
                ).map(level ->
                        Arguments.of(loggerName, level)
                )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "org.springframework.security",
            "org.springframework.security.web.FilterChainProxy",
            "org.springframework.security.authentication.ProviderManager",
            "org.springframework.security.authorization.AuthorizationManager"
    })
    void deniesGeneralSecurityTraceAndDebug(String loggerName) {

        assertThat(filter.decide(event(loggerName, Level.TRACE)))
                .isEqualTo(FilterReply.DENY);

        assertThat(filter.decide(event(loggerName, Level.DEBUG)))
                .isEqualTo(FilterReply.DENY);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "org.springframework.security",
            "org.springframework.security.web.FilterChainProxy",
            "org.springframework.security.authentication.ProviderManager"
    })
    void preservesHigherLevelGeneralSecurityEvents(
            String loggerName
    ) {

        assertThat(filter.decide(event(loggerName, Level.INFO)))
                .isEqualTo(FilterReply.NEUTRAL);

        assertThat(filter.decide(event(loggerName, Level.WARN)))
                .isEqualTo(FilterReply.NEUTRAL);

        assertThat(filter.decide(event(loggerName, Level.ERROR)))
                .isEqualTo(FilterReply.NEUTRAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "com.apexbank.shared.security.SecurityConfig",
            "com.apexbank.shared.security.StrictBearerTokenResolver",
            "com.apexbank.modules.auth.infrastructure.security.jwt.JwtCryptoConfig",
            "com.apexbank.modules.auth.infrastructure.security.jwt.JwtTokenService",
            "com.apexbank.shared.logging.TraceIdFilter",
            "org.hibernate.orm.jdbc.error",
            "org.springframework.web.servlet.DispatcherServlet"
    })
    void doesNotInterfereWithUnrelatedApplicationLogging(
            String loggerName
    ) {

        for (Level level : new Level[]{
                Level.TRACE,
                Level.DEBUG,
                Level.INFO,
                Level.WARN,
                Level.ERROR
        }) {

            assertThat(filter.decide(event(loggerName, level)))
                    .isEqualTo(FilterReply.NEUTRAL);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "com.nimbusdsExample",
            "org.springframework.securityExample",
            "org.springframework.security.oauth2Example"
    })
    void respectsLoggerNamespaceBoundaries(String loggerName) {

        assertThat(filter.decide(event(loggerName, Level.ERROR)))
                .isEqualTo(FilterReply.NEUTRAL);
    }

    @Test
    void nullLoggerNameDoesNotBreakLogging() {

        assertThat(filter.decide(event(null, Level.INFO)))
                .isEqualTo(FilterReply.NEUTRAL);
    }

    private static LoggingEvent event(
            String loggerName,
            Level level
    ) {

        LoggingEvent event = new LoggingEvent();

        event.setLoggerName(loggerName);
        event.setLevel(level);
        event.setMessage("Synthetic logging probe");

        return event;
    }
}

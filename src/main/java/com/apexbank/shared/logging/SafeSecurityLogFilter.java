package com.apexbank.shared.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;

/**
 * Prevents sensitive authentication-library diagnostics
 * from reaching application log appenders.
 */
public final class SafeSecurityLogFilter
        extends Filter<ILoggingEvent> {

    private static final String SPRING_SECURITY =
            "org.springframework.security";

    private static final String SPRING_OAUTH2 =
            "org.springframework.security.oauth2";

    private static final String NIMBUS =
            "com.nimbusds";

    @Override
    public FilterReply decide(ILoggingEvent event) {

        String loggerName = event.getLoggerName();

        if (loggerName == null) {
            return FilterReply.NEUTRAL;
        }

        if (belongsTo(loggerName, SPRING_OAUTH2)
                || belongsTo(loggerName, NIMBUS)) {

            return FilterReply.DENY;
        }

        if (belongsTo(loggerName, SPRING_SECURITY)
                && event.getLevel().toInt()
                <= Level.DEBUG_INT) {

            return FilterReply.DENY;
        }

        return FilterReply.NEUTRAL;
    }

    private static boolean belongsTo(
            String loggerName,
            String namespace
    ) {

        return loggerName.equals(namespace)
                || loggerName.startsWith(namespace + ".");
    }
}

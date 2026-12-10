package com.apexbank.shared.logging;

import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class SafeDatabaseLogFilterTest {

    private final SafeDatabaseLogFilter filter = new SafeDatabaseLogFilter();

    @ParameterizedTest
    @ValueSource(strings = {
            "HHH000247: ErrorCode: 0, SQLState: 23505",
            "ERROR: duplicate key value violates unique constraint \"uk_customer_email_lower\"",
            "ERROR: new row for relation \"otp_challenge\" violates check constraint \"chk_test_registration_insert\"",
            "ERROR: insert or update on table \"employee\" violates foreign key constraint \"fk_employee_user_account\""
    })
    void preservesRecognizedDiagnostics(String message) {
        assertThat(filter.decide(event("org.hibernate.orm.jdbc.error", message))).isEqualTo(FilterReply.NEUTRAL);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ERROR: duplicate key value violates unique constraint \"uk_customer_email_lower\"\nDetail: Key (email)=(private@example.com)",
            "ERROR: invalid input syntax for type uuid: \"private-token\"",
            "ERROR: new row for relation \"private_table\" violates check constraint \"chk_customer_email\"",
            "ERROR: duplicate key value violates unique constraint \"private_value\"",
            "ERROR: Failing row contains (private-password)",
            "select * from customer where password='private'"
    })
    void rejectsRawAndUnrecognizedMessages(String message) {
        assertThat(filter.decide(event("org.hibernate.orm.jdbc.error", message))).isEqualTo(FilterReply.DENY);
    }

    @Test
    void rejectsConnectionDiagnosticsButPreservesApplicationEvents() {
        assertThat(filter.decide(event("org.hibernate.orm.connections.pooling", "jdbc:postgresql://private-host")))
                .isEqualTo(FilterReply.DENY);
        assertThat(filter.decide(event("org.flywaydb.core.FlywayExecutor", "Database: private-url")))
                .isEqualTo(FilterReply.DENY);
        assertThat(filter.decide(event("io.lettuce.core.protocol.ConnectionWatchdog", "private-host")))
                .isEqualTo(FilterReply.DENY);
        assertThat(filter.decide(event("com.apexbank.shared.logging.TraceIdFilter", "HTTP request completed")))
                .isEqualTo(FilterReply.NEUTRAL);
    }

    private static LoggingEvent event(String logger, String message) {
        var event = new LoggingEvent();
        event.setLoggerName(logger);
        event.setMessage(message);
        return event;
    }
}

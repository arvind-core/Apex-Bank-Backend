package com.apexbank.modules.audit.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuditLogDomainTest {

    private static final Instant NOW =
            Instant.parse("2026-11-26T00:00:00Z");

    @Test
    void rejectsUnsupportedHistoricalStateField() {
        assertThatThrownBy(() ->
                AuditLog.createSystemEvent(
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        UUID.randomUUID().toString(),
                        NOW,
                        Map.of("passwordHash", "dummy-value"),
                        Map.of("status", "LOCKED"),
                        null
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnsupportedHistoricalStateValue() {
        assertThatThrownBy(() ->
                AuditLog.createActorEvent(
                        UUID.randomUUID(),
                        "ADMIN",
                        null,
                        "EMPLOYEE_DEACTIVATED",
                        "EMPLOYEE",
                        UUID.randomUUID().toString(),
                        NOW,
                        Map.of("status", "ACTIVE"),
                        Map.of("status", "INVALID_STATUS"),
                        null
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsActionExceedingMaximumLength() {
        assertThatThrownBy(() ->
                AuditLog.createSystemEvent(
                        "A".repeat(101),
                        "USER_ACCOUNT",
                        UUID.randomUUID().toString(),
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsEntityTypeExceedingMaximumLength() {
        assertThatThrownBy(() ->
                AuditLog.createSystemEvent(
                        "ACCOUNT_LOCKED",
                        "E".repeat(101),
                        UUID.randomUUID().toString(),
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsEntityIdExceedingMaximumLength() {
        assertThatThrownBy(() ->
                AuditLog.createSystemEvent(
                        "ACCOUNT_LOCKED",
                        "USER_ACCOUNT",
                        "1".repeat(129),
                        NOW
                )
        ).isInstanceOf(IllegalArgumentException.class);
    }
}

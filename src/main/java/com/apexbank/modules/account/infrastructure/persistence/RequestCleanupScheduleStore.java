package com.apexbank.modules.account.infrastructure.persistence;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class RequestCleanupScheduleStore {
    private final JdbcClient jdbc;

    public Optional<Progress> tryLock() {
        return jdbc.sql("""
                SELECT last_completed_slot, active_slot, active_database_cutoff, active_application_cutoff
                FROM request_cleanup_schedule WHERE id = 1 FOR UPDATE SKIP LOCKED
                """).query((row, index) -> {
                    var slot = row.getObject("active_slot", LocalDate.class);
                    var active = slot == null ? null : new Pass(slot,
                            row.getObject("active_database_cutoff", OffsetDateTime.class).toInstant(),
                            row.getObject("active_application_cutoff", OffsetDateTime.class).toInstant());
                    return new Progress(row.getObject("last_completed_slot", LocalDate.class), active);
                }).optional();
    }

    public void keepActive(Pass pass) {
        requireUpdated(jdbc.sql("""
                UPDATE request_cleanup_schedule
                SET active_slot = :slot, active_database_cutoff = :database, active_application_cutoff = :application
                WHERE id = 1 AND active_slot IS NULL
                """).param("slot", pass.slot()).param("database", pass.databaseCutoff().atOffset(ZoneOffset.UTC))
                .param("application", pass.applicationCutoff().atOffset(ZoneOffset.UTC)).update());
    }

    public void complete(LocalDate slot) {
        requireUpdated(jdbc.sql("""
                UPDATE request_cleanup_schedule SET last_completed_slot = :slot,
                    active_slot = NULL, active_database_cutoff = NULL, active_application_cutoff = NULL
                WHERE id = 1 AND (active_slot IS NULL OR active_slot = :slot)
                  AND (last_completed_slot IS NULL OR last_completed_slot < :slot)
                """).param("slot", slot).update());
    }

    private static void requireUpdated(int updated) {
        if (updated != 1) {
            throw new IllegalStateException("Locked request cleanup progress could not be updated");
        }
    }

    public record Progress(LocalDate lastCompletedSlot, Pass activePass) {}

    public record Pass(LocalDate slot, Instant databaseCutoff, Instant applicationCutoff) {}
}

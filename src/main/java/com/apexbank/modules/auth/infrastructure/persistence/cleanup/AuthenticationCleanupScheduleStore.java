package com.apexbank.modules.auth.infrastructure.persistence.cleanup;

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
public class AuthenticationCleanupScheduleStore {
    private final JdbcClient jdbc;

    public Optional<Progress> tryLock() {
        return jdbc.sql("""
                SELECT last_completed_slot, active_slot, active_cutoff
                FROM authentication_cleanup_schedule WHERE id = 1
                FOR UPDATE SKIP LOCKED
                """).query((row, index) -> {
                    var cutoff = row.getObject("active_cutoff", OffsetDateTime.class);
                    return new Progress(row.getObject("last_completed_slot", LocalDate.class),
                            row.getObject("active_slot", LocalDate.class), cutoff == null ? null : cutoff.toInstant());
                }).optional();
    }

    public void keepActive(LocalDate slot, Instant cutoff) {
        jdbc.sql("""
                UPDATE authentication_cleanup_schedule SET active_slot = :slot, active_cutoff = :cutoff WHERE id = 1
                """).param("slot", slot).param("cutoff", cutoff.atOffset(ZoneOffset.UTC)).update();
    }

    public void complete(LocalDate slot) {
        jdbc.sql("""
                UPDATE authentication_cleanup_schedule
                SET last_completed_slot = :slot, active_slot = NULL, active_cutoff = NULL WHERE id = 1
                """).param("slot", slot).update();
    }

    public record Progress(LocalDate lastCompletedSlot, LocalDate activeSlot, Instant activeCutoff) {}
}

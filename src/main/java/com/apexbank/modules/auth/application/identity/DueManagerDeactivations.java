package com.apexbank.modules.auth.application.identity;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DueManagerDeactivations {
    private final JdbcClient jdbc;
    private final Clock clock;

    @Transactional(readOnly = true, timeout = 3)
    public List<Candidate> findDue(Candidate after, int limit) {
        var parameters = new MapSqlParameterSource("limit", limit)
                .addValue("now", clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC));
        String cursor = "";
        if (after != null) {
            cursor = " AND (deactivation_scheduled_at, id) > (:deadline, :employee)";
            parameters.addValue("deadline", after.deadline().atOffset(ZoneOffset.UTC))
                    .addValue("employee", after.employeeId());
        }
        return jdbc.sql("""
                SELECT id, deactivation_scheduled_at, deactivation_schedule_id
                  FROM employee
                 WHERE status = 'DEACTIVATION_SCHEDULED' AND user_account_role = 'MANAGER'
                   AND deactivation_schedule_id IS NOT NULL AND deactivation_scheduled_at <= :now
                """ + cursor + " ORDER BY deactivation_scheduled_at, id LIMIT :limit")
                .paramSource(parameters).query((row, index) -> new Candidate(row.getObject("id", UUID.class),
                        row.getObject("deactivation_schedule_id", UUID.class),
                        row.getObject("deactivation_scheduled_at", OffsetDateTime.class).toInstant())).list();
    }

    public record Candidate(UUID employeeId, UUID scheduleId, Instant deadline) {}
}

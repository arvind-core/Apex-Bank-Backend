package com.apexbank.modules.auth.application.cleanup;

import com.apexbank.shared.scheduling.Production;
import com.apexbank.modules.auth.application.cleanup.AuthenticationDataCleanup.Result;
import com.apexbank.modules.auth.infrastructure.persistence.cleanup.AuthenticationCleanupScheduleStore;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.domain.BankPolicyValues.AuthenticationCleanupPolicy;
import com.apexbank.modules.idempotency.application.cleanup.IdempotencyRetentionCleanup;
import com.apexbank.shared.scheduling.AuthenticationCleanupRequested;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.function.IntSupplier;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ScheduledAuthenticationCleanup {
    private static final String ENABLED_PROPERTY = "apexbank.auth.cleanup-enabled";
    private static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    private static final int BATCH_SIZE = IdempotencyRetentionCleanup.MAX_BATCH_SIZE;
    private static final int TIMEOUT_SECONDS = 5;
    private final Clock clock;
    private final Environment environment;
    private final BankConfigurationService configuration;
    private final AuthenticationDataCleanup cleanup;
    private final AuthenticationCleanupScheduleStore schedule;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    ScheduledAuthenticationCleanup(Clock clock, Environment environment, BankConfigurationService configuration,
                                   AuthenticationDataCleanup cleanup, AuthenticationCleanupScheduleStore schedule,
                                   JdbcClient jdbc, PlatformTransactionManager transactions) {
        this.clock = clock;
        this.environment = environment;
        this.configuration = configuration;
        this.cleanup = cleanup;
        this.schedule = schedule;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transaction.setTimeout(TIMEOUT_SECONDS);
    }

    /** Runs at most one batch. An empty result means this tick processed no batch. */
    public Optional<Result> runDueBatch() {
        return runDueBatch(() -> Integer.MAX_VALUE);
    }

    @EventListener
    public void process(AuthenticationCleanupRequested event) {
        runDueBatch(event.remainingMillis());
    }

    private Optional<Result> runDueBatch(IntSupplier remainingMillis) {
        if (!enabled(environment)) {
            return Optional.empty();
        }
        AuthenticationDataCleanup.requireStandaloneInvocation();
        if (remainingMillis.getAsInt() < AuthenticationCleanupRequested.MIN_REMAINING_MILLIS) {
            return Optional.empty();
        }
        var result = transaction.execute(status -> runLockedBatch());
        result.ifPresent(AuthenticationDataCleanup::logCommitted);
        return result;
    }

    static boolean enabled(Environment environment) {
        return environment.getActiveProfiles().length != 0 && (environment.matchesProfiles("(local | test) & !prod")
                || Production.enabled(environment))
                && environment.getProperty(ENABLED_PROPERTY, Boolean.class, false);
    }

    private Optional<Result> runLockedBatch() {
        jdbc.sql("SET LOCAL statement_timeout = " + TIMEOUT_SECONDS * 1_000).update();
        var locked = schedule.tryLock();
        if (locked.isEmpty()) {
            return Optional.empty();
        }
        var policy = configuration.findAuthenticationCleanupPolicy();
        if (policy.isEmpty()) {
            return Optional.empty();
        }
        var progress = locked.get();
        LocalDate slot = progress.activeSlot();
        Instant cutoff = progress.activeCutoff();
        if (slot == null) {
            cutoff = clock.instant().truncatedTo(ChronoUnit.MICROS);
            slot = dueSlot(progress.lastCompletedSlot(), policy.get(), cutoff);
            if (slot == null) {
                return Optional.empty();
            }
        }
        var result = cleanup.deleteBatch(cutoff, BATCH_SIZE);
        if (result.idempotencyRecords() == BATCH_SIZE || result.recoveryDeliveryIntents() == BATCH_SIZE
                || result.otpChallenges() == BATCH_SIZE || result.employeeInvitations() == BATCH_SIZE) {
            schedule.keepActive(slot, cutoff);
        } else {
            schedule.complete(slot);
        }
        return Optional.of(result);
    }

    private static LocalDate dueSlot(LocalDate lastCompletedSlot, AuthenticationCleanupPolicy policy, Instant cutoff) {
        var local = cutoff.atZone(INDIA);
        var today = local.toLocalDate();
        boolean todayReached = local.getHour() >= policy.hourIst();
        if (lastCompletedSlot == null) {
            return todayReached ? today : null;
        }
        var latestReached = todayReached ? today : today.minusDays(1);
        long days = ChronoUnit.DAYS.between(lastCompletedSlot, latestReached);
        int interval = policy.intervalDays();
        return days < interval ? null : lastCompletedSlot.plusDays(days / interval * interval);
    }
}

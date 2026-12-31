package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.Production;
import com.apexbank.shared.scheduling.WakeRegistrationUnavailable;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

final class DemandWakes {
    private static final Logger LOG = LoggerFactory.getLogger(DemandWakes.class);
    static final int MIN_REMAINING_MILLIS = 90_000;
    private static final int MAX_REMAINING_MILLIS = 180_000;
    private static final int NO_PROGRESS_LIMIT = 5;
    private static final int REPAIR_LIMIT = 128;

    interface Transport {
        void register(UUID revision, Instant due, Instant now);
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final Environment environment;
    private final Transport transport;
    private final Runnable flush;
    private final Set<WakeJob> producers;
    private final Set<WakeJob> consumers;
    private final ThreadLocal<Invocation> running = new ThreadLocal<>();

    DemandWakes(JdbcClient jdbc, TransactionTemplate transactions, Clock clock, Environment environment,
                Transport transport, Runnable flush, Set<WakeJob> producers) {
        this(jdbc, transactions, clock, environment, transport, flush, producers, Set.of(WakeJob.values()));
    }

    DemandWakes(JdbcClient jdbc, TransactionTemplate transactions, Clock clock, Environment environment,
                Transport transport, Runnable flush, Set<WakeJob> producers, Set<WakeJob> consumers) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.clock = clock;
        this.environment = environment;
        this.transport = transport;
        this.flush = flush;
        this.producers = Set.copyOf(producers);
        this.consumers = Set.copyOf(consumers);
    }

    final TransactionExecutionListener listener = new TransactionExecutionListener() {
        @Override
        public void afterBegin(TransactionExecution tx, Throwable failure) {
            if (failure == null && !tx.isReadOnly() && !tx.isNested()) {
                try {
                    jdbc.sql("SET LOCAL apex.dispatch = 'on'").update();
                } catch (RuntimeException unavailable) {
                    tx.setRollbackOnly();
                }
            }
        }

        @Override
        public void beforeCommit(TransactionExecution tx) {
            if (tx.isReadOnly() || tx.isNested()) {
                return;
            }
            flush.run();
            var changes = jdbc.sql("SELECT coalesce(current_setting('apex.changes', true),'')")
                    .query(String.class).single();
            if (changes.isEmpty()) {
                return;
            }
            var tables = Set.of(changes.split(","));
            var invocation = running.get();
            for (var job : WakeJob.values()) {
                if (!job.changed(tables)) {
                    continue;
                }
                if (invocation != null && invocation.job == job) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            invocation.committedChange |= status == STATUS_COMMITTED;
                        }
                    });
                } else if (producers.contains(job) && job.applicable(environment)) {
                    lock(job);
                    Instant now = now();
                    armNext(job, now, 0);
                }
            }
            jdbc.sql("SET LOCAL apex.changes = ''").update();
        }
    };

    RepairResult reconcile(WakeJob job, boolean apply) {
        if (!consumers.contains(job) || !job.applicable(environment)) {
            throw new IllegalStateException("Wake repair family unavailable");
        }
        if (!apply) {
            Instant now = now();
            return new RepairResult(job.next(jdbc, now, environment).isPresent(), hasLiveClaim(job, now), 0, false);
        }
        return transactions.execute(tx -> {
            lock(job);
            Instant now = now();
            var next = job.next(jdbc, now, environment);
            if (hasLiveClaim(job, now)) {
                return new RepairResult(next.isPresent(), true, 0, false);
            }
            // Remove colliding rows first, then retire a limited number of obsolete revisions.
            var deadline = next.orElse(null);
            int retired = jdbc.sql("""
                    DELETE FROM worker_wake WHERE id IN (
                        SELECT id FROM worker_wake WHERE job=:job
                        ORDER BY (planned_slot IS NOT DISTINCT FROM :slot AND (immediate OR due_at=:due)) DESC,
                            due_at, id LIMIT :limit
                    )
                    """).param("job", job.name()).param("limit", REPAIR_LIMIT)
                    .param("slot", deadline == null || deadline.slot() == null ? null : utc(deadline.slot()),
                            java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("due", deadline == null ? utc(now) : utc(deadline.due())).update();
            boolean registered = armNext(job, now, 0);
            return new RepairResult(next.isPresent(), false, retired, registered);
        });
    }

    record RepairResult(boolean workFound, boolean liveClaim, int retired, boolean registered) {}

    private boolean armNext(WakeJob job, Instant now, int stalls) {
        var next = job.next(jdbc, now, environment);
        if (next.isEmpty()) {
            return false;
        }
        var first = next.orElseThrow();
        boolean blocked = stalls > 0 || jdbc.sql("SELECT EXISTS (SELECT 1 FROM worker_wake WHERE job=:job AND exhausted)")
                .param("job", job.name()).query(Boolean.class).single();
        var future = blocked ? job.nextFuture(jdbc, now, environment) : Optional.<WakeJob.Deadline>empty();
        if (first.due().isAfter(now) || future.isEmpty()) {
            return arm(job, now, first, stalls);
        }

        var upcoming = future.orElseThrow();
        if (stalls > 0 && stalls < NO_PROGRESS_LIMIT && Objects.equals(first.slot(), upcoming.slot())
                && !upcoming.due().isAfter(retryAt(now, stalls))) {
            // The next real deadline also gives the stalled work an opportunity to run.
            return arm(job, now, upcoming, 0);
        }
        boolean registered = arm(job, now, first, stalls);
        return arm(job, now, upcoming, 0) || registered;
    }

    private static Instant retryAt(Instant now, int stalls) {
        return now.plusSeconds(15L << (stalls - 1));
    }

    private boolean arm(WakeJob job, Instant now, WakeJob.Deadline next, int stalls) {
        boolean immediate = !next.due().isAfter(now);
        // A new producer may share an equivalent pending wake. Its transaction
        // commits under the same family lock used by the consumer's claim.
        boolean covered = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM worker_wake WHERE job=:job AND lease_token IS NULL
                    AND planned_slot IS NOT DISTINCT FROM :slot
                    AND ((:immediate AND (immediate OR due_at <= :now)) OR (NOT :immediate AND due_at=:due)))
                """).param("job", job.name()).param("immediate", immediate).param("now", utc(now))
                .param("due", utc(next.due())).param("slot", next.slot() == null ? null : utc(next.slot()),
                        java.sql.Types.TIMESTAMP_WITH_TIMEZONE).query(Boolean.class).single();
        if (covered) {
            return false;
        }

        boolean exhausted = immediate && stalls >= NO_PROGRESS_LIMIT;
        Instant due = immediate ? now : next.due();
        if (immediate && stalls > 0 && !exhausted) {
            due = retryAt(now, stalls);
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO worker_wake(id,job,due_at,planned_slot,continuation,immediate,exhausted)
                VALUES (:id,:job,:due,:slot,:count,:immediate,:exhausted)
                """).param("id", id).param("job", job.name()).param("due", utc(due))
                .param("slot", next.slot() == null ? null : utc(next.slot()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("count", immediate ? stalls : 0).param("immediate", immediate).param("exhausted", exhausted)
                .update();
        if (exhausted) {
            LOG.warn("event=WAKE_REPAIR_REQUIRED family={}", job);
            return false;
        }
        fence(id);
        try {
            transport.register(id, due, now);
        } catch (RuntimeException failure) {
            LOG.warn("event=WAKE_REGISTRATION_UNCONFIRMED family={} failureType={}", job, failure.getClass().getSimpleName());
            if (!job.optionalRegistration()) {
                throw new WakeRegistrationUnavailable();
            }
            // Keep durable work and suppress repeat registration for this
            // deadline until an operator inspects and repairs the family.
            jdbc.sql("UPDATE worker_wake SET exhausted=true WHERE id=:id").param("id", id).update();
            return false;
        }
        return true;
    }

    private void lock(WakeJob job) {
        jdbc.sql("SELECT pg_advisory_xact_lock(2147120610, hashtext(:job))")
                .param("job", job.name()).query((row, index) -> true).single();
    }

    private boolean hasLiveClaim(WakeJob job, Instant now) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM worker_wake WHERE job=:job AND lease_until > :now)")
                .param("job", job.name()).param("now", utc(now)).query(Boolean.class).single();
    }

    private void fence(UUID id) {
        if (!jdbc.sql("SELECT pg_try_advisory_xact_lock(:key)").param("key", id.getLeastSignificantBits())
                .query(Boolean.class).single()) {
            throw new IllegalStateException("Wake registration in progress");
        }
    }

    void receive(UUID id, IntSupplier remaining, Consumer<Map<String, Object>> dispatch) {
        requireBudget(remaining);
        Claim claim = transactions.execute(tx -> claim(id, remaining));
        if (claim == null) {
            return;
        }
        if (claim.token() == null) {
            throw new IllegalStateException("Wake family already running");
        }
        var invocation = new Invocation(claim.job());
        var before = claim.job().nextForSlot(jdbc, now(), claim.slot(), environment);
        boolean failed = false;
        try {
            running.set(invocation);
            if (before.isPresent() && !before.orElseThrow().due().isAfter(now())
                    && Objects.equals(before.orElseThrow().slot(), claim.slot())) {
                requireBudget(remaining);
                dispatch.accept(claim.event());
            }
        } catch (RuntimeException failure) {
            failed = true;
            LOG.warn("event=WAKE_DISPATCH_INCOMPLETE family={} failureType={}", claim.job(), failure.getClass().getSimpleName());
        } finally {
            running.remove();
        }
        if (remaining.getAsInt() < 10_000) {
            throw new IllegalStateException("Insufficient time to rearm");
        }
        boolean dispatchFailed = failed;
        transactions.executeWithoutResult(tx -> {
            lock(claim.job());
            Instant now = now();
            if (jdbc.sql("DELETE FROM worker_wake WHERE id=:id AND lease_token=:token AND lease_until > :now")
                    .param("id", id).param("token", claim.token()).param("now", utc(now)).update() != 1) {
                throw new IllegalStateException("Wake lease superseded");
            }
            jdbc.sql("DELETE FROM worker_wake WHERE job=:job AND contended AND lease_token IS NULL")
                    .param("job", claim.job().name()).update();
            var next = claim.job().nextForSlot(jdbc, now, claim.slot(), environment);
            boolean stalled = !invocation.committedChange && (dispatchFailed || before.equals(next));
            // Some candidates represent immediate work using the current clock.
            if (!invocation.committedChange && next.isPresent() && before.isPresent()) {
                var previous = before.orElseThrow();
                var pending = next.orElseThrow();
                stalled |= !previous.due().isAfter(now) && !pending.due().isAfter(now)
                        && Objects.equals(previous.slot(), pending.slot());
            }
            armNext(claim.job(), now, stalled ? claim.continuation() + 1 : 0);
        });
    }

    private Claim claim(UUID id, IntSupplier remaining) {
        fence(id);
        var family = jdbc.sql("SELECT job FROM worker_wake WHERE id=:id")
                .param("id", id).query(String.class).optional();
        if (family.isEmpty()) {
            return null;
        }
        WakeJob job = WakeJob.valueOf(family.orElseThrow());
        lock(job);
        Instant now = now();
        if (!consumers.contains(job) || !Production.job(environment, job.name()) || !job.applicable(environment)) {
            throw new IllegalStateException("Wake family unavailable");
        }
        return jdbc.sql("SELECT * FROM worker_wake WHERE id=:id").param("id", id)
                .query((row, index) -> {
                    var slot = row.getObject("planned_slot", OffsetDateTime.class);
                    if (row.getBoolean("exhausted")) {
                        throw new IllegalStateException("Wake requires repair");
                    }
                    if (row.getObject("due_at", OffsetDateTime.class).toInstant().isAfter(now)) {
                        throw new IllegalStateException("Wake is premature");
                    }
                    return new Claim(job, UUID.randomUUID(), slot == null ? null : slot.toInstant(), row.getInt("continuation"));
                }).optional().map(claim -> {
                    int budget = requireBudget(remaining);
                    if (hasLiveClaim(job, now)) {
                        jdbc.sql("UPDATE worker_wake SET contended=true WHERE id=:id AND lease_token IS NULL")
                                .param("id", id).update();
                        return new Claim(job, null, claim.slot(), claim.continuation());
                    }
                    jdbc.sql("UPDATE worker_wake SET lease_token=:token,lease_until=:until,contended=false WHERE id=:id")
                            .param("token", claim.token()).param("until", utc(now.plusMillis(budget).plusSeconds(5)))
                            .param("id", id).update();
                    return claim;
                }).orElse(null);
    }

    private static int requireBudget(IntSupplier remaining) {
        int budget = remaining.getAsInt();
        if (budget < MIN_REMAINING_MILLIS || budget > MAX_REMAINING_MILLIS || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Insufficient or invalid worker time");
        }
        return budget;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static final class Invocation {
        private final WakeJob job;
        private boolean committedChange;

        private Invocation(WakeJob job) {
            this.job = job;
        }
    }

    private record Claim(WakeJob job, UUID token, Instant slot, int continuation) {
        Map<String, Object> event() {
            return slot == null ? Map.of("type", job.name()) : Map.of("type", job.name(), "plannedSlot", slot.toString());
        }
    }
}

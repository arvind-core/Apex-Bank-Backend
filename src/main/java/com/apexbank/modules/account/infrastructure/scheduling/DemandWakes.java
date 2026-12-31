package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.Production;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionTemplate;

final class DemandWakes {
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
    // The input queue receipt covers this job until rearming commits. Other
    // families (e.g. generation -> mail) still need independent registration.
    private final ThreadLocal<WakeJob> running = new ThreadLocal<>();

    DemandWakes(JdbcClient jdbc, TransactionTemplate transactions, Clock clock, Environment environment,
                Transport transport, Runnable flush, Set<WakeJob> producers) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.clock = clock;
        this.environment = environment;
        this.transport = transport;
        this.flush = flush;
        this.producers = Set.copyOf(producers);
    }

    // Kept separate from the bean so Boot cannot try to construct the
    // transaction manager through its own listener customizer.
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
            if (!changes.isEmpty()) {
                var tables = Set.of(changes.split(","));
                for (var job : WakeJob.values()) {
                    if (producers.contains(job) && job != running.get() && job.changed(tables) && job.applicable(environment)) {
                        arm(job, null);
                    }
                }
            }
        }
    };

    // Explicit, bounded rollout reconciliation. Never called on ordinary startup.
    void reconcile(WakeJob job) {
        if (!producers.contains(job) || !job.applicable(environment)) {
            throw new IllegalStateException("Wake producer is disabled");
        }
        transactions.executeWithoutResult(tx -> {
            // Explicit repair supersedes a lost provider registration or
            // exhausted queue receipt. Never replace a live invocation.
            jdbc.sql("""
                    DELETE FROM worker_wake WHERE job=:job AND (lease_until IS NULL OR lease_until <= :now)
                    """).param("job", job.name()).param("now", utc(clock.instant())).update();
            arm(job, null);
        });
    }

    private void arm(WakeJob job, Claim previous) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        job.next(jdbc, now).ifPresent(next -> {
            int continuation = previous != null && !next.due().isAfter(now) ? previous.continuation() + 1 : 0;
            if (continuation > 64) {
                throw new IllegalStateException("Wake continuation exhausted");
            }
            UUID id = UUID.randomUUID();
            // A concurrent claim moves the existing revision out of the partial
            // index. ON CONFLICT locks the winner until this producer commits.
            var registered = jdbc.sql("""
                    INSERT INTO worker_wake(id,job,due_at,planned_slot,continuation)
                    VALUES (:id,:job,:due,:slot,:count)
                    ON CONFLICT (job,due_at) WHERE lease_token IS NULL
                    DO UPDATE SET job=excluded.job RETURNING id
                    """).param("id", id).param("job", job.name()).param("due", utc(next.due()))
                    .param("slot", next.slot() == null ? null : utc(next.slot()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("count", continuation).query(UUID.class).single();
            if (id.equals(registered)) {
                fence(id);
                transport.register(id, next.due(), now);
            }
        });
    }

    private void fence(UUID id) {
        // A message can arrive before the INSERT is visible. Never acknowledge
        // a missing row while the creating transaction still owns this lock.
        if (!jdbc.sql("SELECT pg_try_advisory_xact_lock(:key)").param("key", id.getLeastSignificantBits())
                .query(Boolean.class).single()) {
            throw new IllegalStateException("Wake registration in progress");
        }
    }

    void receive(UUID id, IntSupplier remaining, Consumer<Map<String, Object>> dispatch) {
        requireBudget(remaining);
        Claim claim = transactions.execute(tx -> claim(id));
        if (claim == null) {
            return;
        }
        try {
            running.set(claim.job());
            var next = claim.job().next(jdbc, clock.instant());
            if (next.isPresent() && !next.get().due().isAfter(clock.instant())
                    && Objects.equals(next.get().slot(), claim.slot())) {
                requireBudget(remaining);
                dispatch.accept(claim.event());
            }
            if (remaining.getAsInt() < 10_000) {
                throw new IllegalStateException("Insufficient time to rearm");
            }
            transactions.executeWithoutResult(tx -> {
                if (jdbc.sql("DELETE FROM worker_wake WHERE id=:id AND lease_token=:token")
                        .param("id", id).param("token", claim.token()).update() != 1) {
                    throw new IllegalStateException("Wake lease superseded");
                }
                arm(claim.job(), claim);
            });
        } finally {
            running.remove();
        }
    }

    private Claim claim(UUID id) {
        fence(id);
        Instant now = clock.instant();
        return jdbc.sql("SELECT * FROM worker_wake WHERE id=:id FOR UPDATE").param("id", id)
                .query((row, index) -> {
                    WakeJob job = WakeJob.valueOf(row.getString("job"));
                    var lease = row.getObject("lease_until", OffsetDateTime.class);
                    var slot = row.getObject("planned_slot", OffsetDateTime.class);
                    if (!producers.contains(job) || !Production.job(environment, job.name())
                            || !job.applicable(environment) || row.getObject("due_at", OffsetDateTime.class).toInstant().isAfter(now)
                            || lease != null && lease.toInstant().isAfter(now)) {
                        throw new IllegalStateException("Wake disabled, premature or already running");
                    }
                    return new Claim(job, UUID.randomUUID(), slot == null ? null : slot.toInstant(), row.getInt("continuation"));
                }).optional().map(claim -> {
                    jdbc.sql("UPDATE worker_wake SET lease_token=:token,lease_until=:until WHERE id=:id")
                            .param("token", claim.token()).param("until", utc(now.plusSeconds(180))).param("id", id).update();
                    return claim;
                }).orElse(null);
    }

    private static void requireBudget(IntSupplier remaining) {
        if (remaining.getAsInt() < 90_000 || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Insufficient worker time");
        }
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private record Claim(WakeJob job, UUID token, Instant slot, int continuation) {
        Map<String, Object> event() {
            return slot == null ? Map.of("type", job.name()) : Map.of("type", job.name(), "plannedSlot", slot.toString());
        }
    }
}

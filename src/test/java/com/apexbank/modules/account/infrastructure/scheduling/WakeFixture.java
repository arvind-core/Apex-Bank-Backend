package com.apexbank.modules.account.infrastructure.scheduling;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** The production transaction hook and a disposable, manually driven queue. */
public final class WakeFixture implements AutoCloseable {
    public record Message(UUID id, Instant due) {}
    public final List<Message> messages = new CopyOnWriteArrayList<>();
    public boolean uncertain;
    private final JpaTransactionManager manager;
    private final DemandWakes wakes;
    private final BiConsumer<String, Instant> dispatch;
    private final JdbcClient jdbc;

    public WakeFixture(PlatformTransactionManager transactions, JdbcClient jdbc, Clock clock, Runnable flush,
                       Consumer<String> dispatch, String... jobs) {
        this(transactions, jdbc, clock, flush, (job, slot) -> dispatch.accept(job), jobs);
    }

    public WakeFixture(PlatformTransactionManager transactions, JdbcClient jdbc, Clock clock, Runnable flush,
                       BiConsumer<String, Instant> dispatch, String... jobs) {
        this.manager = (JpaTransactionManager) transactions;
        this.dispatch = dispatch;
        this.jdbc = jdbc;
        var env = new MockEnvironment().withProperty("apexbank.production.enabled", "true")
                .withProperty("apexbank.production.jobs", String.join(",", jobs))
                .withProperty("apexbank.account.request-cleanup-enabled",
                        Boolean.toString(List.of(jobs).contains("REQUEST_CLEANUP")));
        env.setActiveProfiles("prod");
        wakes = new DemandWakes(jdbc, new TransactionTemplate(manager), clock, env, (id, due, now) -> {
            messages.add(new Message(id, due));
            if (uncertain) {
                throw new IllegalStateException("Lost confirmation");
            }
        }, flush, java.util.Arrays.stream(jobs).map(WakeJob::valueOf).collect(java.util.stream.Collectors.toSet()));
        manager.addListener(wakes.listener);
    }

    public void deliver(Message message, int budget) {
        wakes.receive(message.id(), () -> budget, event ->
                dispatch.accept((String) event.get("type"), event.containsKey("plannedSlot")
                        ? Instant.parse((String) event.get("plannedSlot")) : null));
        messages.remove(message);
    }

    public boolean repair(String family) {
        return wakes.reconcile(WakeJob.valueOf(family), true).registered();
    }

    /** Delivers a repaired due wake and its duplicate against existing domain fixtures. */
    public static void dispatchDue(PlatformTransactionManager transactions, JdbcClient jdbc, Clock clock,
                                   String job, Runnable worker) {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        try (var queue = forExistingWork(transactions, jdbc, clock, (type, slot) -> {
            if (!job.equals(type)) {
                throw new AssertionError("Unexpected wake family " + type);
            }
            calls.incrementAndGet();
            worker.run();
        }, job)) {
            if (!queue.repair(job) || queue.messages.getFirst().due().isAfter(clock.instant())) {
                throw new AssertionError("Expected a due wake for " + job);
            }
            var message = queue.messages.getFirst();
            queue.deliver(message, 150_000);
            queue.deliver(message, 150_000);
            if (calls.get() != 1) {
                throw new AssertionError("Expected one invocation of " + job);
            }
        }
    }

    public static WakeFixture forExistingWork(PlatformTransactionManager transactions, JdbcClient jdbc, Clock clock,
                                              BiConsumer<String, Instant> dispatch, String... jobs) {
        var manager = (JpaTransactionManager) transactions;
        var factory = Objects.requireNonNull(manager.getEntityManagerFactory());
        Runnable flush = () -> Objects.requireNonNull(EntityManagerFactoryUtils.getTransactionalEntityManager(factory)).flush();
        return new WakeFixture(manager, jdbc, clock, flush, dispatch, jobs);
    }

    public void drain(Instant through) {
        drain(through, 32);
    }

    public int drain(Instant through, int limit) {
        for (int delivered = 0; delivered <= limit; delivered++) {
            var next = messages.stream().filter(message -> !message.due().isAfter(through))
                    .min(Comparator.comparing(Message::due));
            if (next.isEmpty()) {
                return delivered;
            }
            if (delivered == limit) {
                break;
            }
            deliver(next.get(), 150_000);
        }
        throw new AssertionError("Unexpected continuation loop");
    }

    @Override
    public void close() {
        manager.getTransactionExecutionListeners().remove(wakes.listener);
        jdbc.sql("DELETE FROM worker_wake").update();
    }
}

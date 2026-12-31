package com.apexbank.modules.account.infrastructure.scheduling;

import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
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
    private final Consumer<String> dispatch;
    private final JdbcClient jdbc;

    public WakeFixture(PlatformTransactionManager transactions, JdbcClient jdbc, Clock clock, Runnable flush,
                       Consumer<String> dispatch, String... jobs) {
        this.manager = (JpaTransactionManager) transactions;
        this.dispatch = dispatch;
        this.jdbc = jdbc;
        var env = new MockEnvironment().withProperty("apexbank.production.enabled", "true")
                .withProperty("apexbank.production.jobs", String.join(",", jobs));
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
        wakes.receive(message.id(), () -> budget, event -> dispatch.accept((String) event.get("type")));
        messages.remove(message);
    }

    public void drain(Instant through) {
        for (int i = 0; i < 32; i++) {
            var next = messages.stream().filter(message -> !message.due().isAfter(through))
                    .min(Comparator.comparing(Message::due));
            if (next.isEmpty()) {
                return;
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

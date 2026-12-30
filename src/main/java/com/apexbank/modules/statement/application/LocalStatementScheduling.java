package com.apexbank.modules.statement.application;

import static com.apexbank.modules.statement.domain.StatementTiming.MAINTENANCE_INTERVAL_MILLIS;

import com.apexbank.shared.scheduling.StatementJobRequested;
import com.apexbank.shared.scheduling.StatementJobRequested.Kind;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@Profile("local & !test & !prod")
@EnableScheduling
@RequiredArgsConstructor
class LocalStatementScheduling {
    private final StatementWorker worker;

    @Scheduled(fixedDelay = MAINTENANCE_INTERVAL_MILLIS)
    void maintenance() {
        tick(Kind.MAINTENANCE);
    }

    @Scheduled(fixedDelay = 60_000)
    void generation() {
        tick(Kind.GENERATION);
    }

    private void tick(Kind kind) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(55);
        worker.process(new StatementJobRequested(kind, () ->
                (int) Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))));
    }
}

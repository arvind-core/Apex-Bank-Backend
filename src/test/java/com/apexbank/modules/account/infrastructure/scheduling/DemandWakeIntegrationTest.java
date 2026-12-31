package com.apexbank.modules.account.infrastructure.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.apexbank.TestcontainersConfiguration;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class DemandWakeIntegrationTest {
    private static final Instant NOW = Instant.parse("2026-12-30T19:30:00Z");
    @Autowired private JdbcClient jdbc;
    @Autowired private PlatformTransactionManager manager;

    @Test
    void emptyRolloutFindsNoBusinessDeadlineOrPreparationAcrossEveryFamily() {
        for (var job : WakeJob.values()) {
            assertThat(job.next(jdbc, NOW)).as(job.name()).isEmpty();
        }
        assertThat(jdbc.sql("SELECT count(*) FROM worker_wake").query(Long.class).single()).isZero();
    }

    @Test
    void noStartupOrIdleTimerAndShortInvocationDoesNotConnect() {
        var database = mock(JdbcClient.class);
        var transport = mock(DemandWakes.Transport.class);
        for (var time : new Instant[]{NOW, NOW.plusSeconds(86_400)}) {
            var worker = new DemandWakes(database, new TransactionTemplate(manager), Clock.fixed(time, ZoneOffset.UTC),
                    new MockEnvironment(), transport, () -> {}, EnumSet.allOf(WakeJob.class));
            assertThatThrownBy(() -> worker.receive(UUID.randomUUID(), () -> 0, event -> {
                throw new AssertionError();
            })).isInstanceOf(IllegalStateException.class);
        }
        verifyNoInteractions(database, transport);
    }

    @Test
    void coldConsumerRejectsUnlistedJobThenIgnoresCancelledAndDuplicateRevision() {
        var env = new MockEnvironment().withProperty("apexbank.production.enabled", "true");
        env.setActiveProfiles("prod");
        var transport = mock(DemandWakes.Transport.class);
        var id = UUID.randomUUID();
        jdbc.sql("INSERT INTO worker_wake(id,job,due_at,continuation) VALUES (:id,'STATEMENT_GENERATION',:due,0)")
                .param("id", id).param("due", NOW.atOffset(ZoneOffset.UTC)).update();
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                var worker = new DemandWakes(jdbc, new TransactionTemplate(manager), Clock.fixed(NOW, ZoneOffset.UTC),
                        env, transport, () -> {}, EnumSet.allOf(WakeJob.class));
                Runnable receive = () -> worker.receive(id, () -> 120_000, event -> {
                    throw new AssertionError("No statement is pending");
                });
                if (attempt == 0) {
                    assertThatThrownBy(receive::run).isInstanceOf(IllegalStateException.class);
                    env.setProperty("apexbank.production.jobs", "STATEMENT_GENERATION");
                } else {
                    receive.run();
                }
            }
            verifyNoInteractions(transport);
        } finally {
            jdbc.sql("DELETE FROM worker_wake WHERE id=:id").param("id", id).update();
        }
    }
}

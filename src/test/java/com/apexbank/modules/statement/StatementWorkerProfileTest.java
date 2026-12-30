package com.apexbank.modules.statement;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.apexbank.modules.statement.application.GenerateStatement;
import com.apexbank.modules.statement.application.StatementStorage;
import com.apexbank.modules.statement.application.StatementWorker;
import com.apexbank.modules.statement.infrastructure.StatementCache;
import com.apexbank.modules.statement.infrastructure.StatementWorkStore;
import com.apexbank.shared.email.AttachmentEmailSender;
import com.apexbank.shared.scheduling.StatementJobRequested;
import com.apexbank.shared.scheduling.StatementJobRequested.Kind;
import java.time.Clock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class StatementWorkerProfileTest {
    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "default"})
    void rejectsEveryPhaseWhenTheProfileVetoesStatementWork(String profiles) {
        var environment = new MockEnvironment().withProperty("apexbank.statement.generation-enabled", "true")
                .withProperty("apexbank.statement.delivery-enabled", "true")
                .withProperty("apexbank.statement.cleanup-enabled", "true");
        environment.setActiveProfiles(profiles.split(","));
        var store = mock(StatementWorkStore.class);
        var storage = mock(StatementStorage.class);
        var mail = mock(AttachmentEmailSender.class);
        var worker = new StatementWorker(environment, store, mock(GenerateStatement.class), storage, mail,
                mock(StatementCache.class), Clock.systemUTC());
        worker.process(new StatementJobRequested(Kind.GENERATION, () -> 90_000));
        worker.process(new StatementJobRequested(Kind.MAINTENANCE, () -> 90_000));
        verifyNoInteractions(store, storage, mail);
    }

    @org.junit.jupiter.api.Test
    void productionGenerationChecksBudgetBeforeClaimingWork() {
        var environment = new MockEnvironment().withProperty("apexbank.production.enabled", "true")
                .withProperty("apexbank.statement.generation-enabled", "true");
        environment.setActiveProfiles("prod");
        var store = mock(StatementWorkStore.class);
        var storage = mock(StatementStorage.class);
        var worker = new StatementWorker(environment, store, mock(GenerateStatement.class), storage,
                mock(AttachmentEmailSender.class), mock(StatementCache.class), Clock.systemUTC());
        worker.process(new StatementJobRequested(Kind.GENERATION, () -> 5_999));
        verifyNoInteractions(store);
        worker.process(new StatementJobRequested(Kind.GENERATION, () -> 60_000));
        org.mockito.Mockito.verify(store).expireGeneration();
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).claimGeneration();
    }
}

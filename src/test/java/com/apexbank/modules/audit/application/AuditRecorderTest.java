package com.apexbank.modules.audit.application;

import com.apexbank.modules.audit.domain.AuditLog;
import com.apexbank.modules.audit.infrastructure.persistence.AuditLogRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class AuditRecorderTest {

    @Test
    void usesInjectedClockForAuditTimestamp() {
        Instant expectedTimestamp =
                Instant.parse("2026-11-26T10:00:00Z");

        Clock fixedClock = Clock.fixed(
                expectedTimestamp,
                ZoneOffset.UTC
        );

        AuditLogRepository repository = mock(AuditLogRepository.class);

        AuditRecorder recorder = new AuditRecorder(repository, fixedClock);

        String entityId = UUID.randomUUID().toString();

        recorder.recordSystemEvent(
                "ACCOUNT_LOCKED",
                "USER_ACCOUNT",
                entityId
        );

        ArgumentCaptor<AuditLog> captor = ArgumentCaptor.forClass(AuditLog.class);

        verify(repository).saveAndFlush(captor.capture());

        AuditLog recordedEvent = captor.getValue();

        assertThat(recordedEvent.getCreatedAt())
                .isEqualTo(expectedTimestamp);

        assertThat(recordedEvent.getEntityId())
                .isEqualTo(entityId);
    }
}

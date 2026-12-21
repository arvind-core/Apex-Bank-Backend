package com.apexbank.modules.audit.application;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.domain.AuditLog;
import com.apexbank.modules.audit.infrastructure.persistence.AuditLogRepository;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuditRecorder {

    private final AuditLogRepository auditLogRepository;
    private final Clock clock;

    public AuditRecorder(
            AuditLogRepository auditLogRepository,
            Clock clock
    ) {
        this.auditLogRepository = Objects.requireNonNull(
                auditLogRepository,
                "auditLogRepository must not be null"
        );
        this.clock = Objects.requireNonNull(
                clock,
                "clock must not be null"
        );
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordSystemEvent(
            String action,
            String entityType,
            String entityId
    ) {
        AuditLog event = AuditLog.createSystemEvent(
                action,
                entityType,
                entityId,
                clock.instant()
        );

        auditLogRepository.saveAndFlush(event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordSystemEvent(
            String action,
            String entityType,
            String entityId,
            AuditState oldState,
            AuditState newState,
            String reason
    ) {
        AuditLog event = AuditLog.createSystemEvent(
                action,
                entityType,
                entityId,
                clock.instant(),
                oldState == null ? null : oldState.asMap(),
                newState == null ? null : newState.asMap(),
                reason
        );

        auditLogRepository.saveAndFlush(event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordActorEvent(
            UUID actorId,
            String actorRole,
            UUID branchId,
            String action,
            String entityType,
            String entityId
    ) {
        AuditLog event = AuditLog.createActorEvent(
                actorId,
                actorRole,
                branchId,
                action,
                entityType,
                entityId,
                clock.instant()
        );

        auditLogRepository.saveAndFlush(event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordActorEvent(
            UUID actorId,
            String actorRole,
            UUID branchId,
            String action,
            String entityType,
            String entityId,
            AuditState oldState,
            AuditState newState,
            String reason
    ) {
        AuditLog event = AuditLog.createActorEvent(
                actorId,
                actorRole,
                branchId,
                action,
                entityType,
                entityId,
                clock.instant(),
                oldState == null ? null : oldState.asMap(),
                newState == null ? null : newState.asMap(),
                reason
        );

        auditLogRepository.saveAndFlush(event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordActorOutcome(UUID actorId, String actorRole, UUID branchId, String action, String entityType,
                                   String entityId, AuditCommunication communication) {
        recordActorOutcome(actorId, actorRole, branchId, action, entityType, entityId, null, null, null, communication);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordActorOutcome(UUID actorId, String actorRole, UUID branchId, String action, String entityType,
                                   String entityId, AuditState oldState, AuditState newState, String reason,
                                   AuditCommunication communication) {
        AuditLog event = AuditLog.createActorEvent(actorId, actorRole, branchId, action, entityType, entityId,
                clock.instant(), oldState == null ? null : oldState.asMap(), newState == null ? null : newState.asMap(),
                reason);
        event.markCommunication(communication);
        auditLogRepository.saveAndFlush(event);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordSystemOutcome(String action, String entityType, String entityId,
                                    AuditCommunication communication) {
        recordSystemOutcome(action, entityType, entityId, null, null, null, communication);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void recordSystemOutcome(String action, String entityType, String entityId, AuditState oldState,
                                    AuditState newState, String reason, AuditCommunication communication) {
        AuditLog event = AuditLog.createSystemEvent(action, entityType, entityId, clock.instant(),
                oldState == null ? null : oldState.asMap(), newState == null ? null : newState.asMap(), reason);
        event.markCommunication(communication);
        auditLogRepository.saveAndFlush(event);
    }
}

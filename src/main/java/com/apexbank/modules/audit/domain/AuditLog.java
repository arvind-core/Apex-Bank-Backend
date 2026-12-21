package com.apexbank.modules.audit.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import com.apexbank.shared.notification.NotificationType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "audit_log")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AuditLog {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "user_account_id", updatable = false)
    private UUID userAccountId;

    @Column(name = "actor_role", length = 32, updatable = false)
    private String actorRole;

    @Column(name = "branch_id", updatable = false)
    private UUID branchId;

    @Column(name = "action", nullable = false, length = 100, updatable = false)
    private String action;

    @Column(name = "entity_type", nullable = false, length = 100, updatable = false)
    private String entityType;

    @Column(name = "entity_id", nullable = false, length = 128, updatable = false)
    private String entityId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "old_state", columnDefinition = "jsonb", updatable = false)
    private Map<String, String> oldState;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "new_state", columnDefinition = "jsonb", updatable = false)
    private Map<String, String> newState;

    @Column(name = "reason", columnDefinition = "text", updatable = false)
    private String reason;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;


    @Enumerated(EnumType.STRING)
    @Column(length = 48, updatable = false)
    private NotificationType communicationType;

    @Enumerated(EnumType.STRING)
    @Column(length = 32, updatable = false)
    private AuditCommunication.Audience communicationAudience;

    @Column(updatable = false)
    private UUID communicationSubject;

    @Column(updatable = false)
    private UUID communicationReference;

    public void markCommunication(AuditCommunication communication) {
        if (id != null || communicationType != null) {
            throw new IllegalStateException("Audit communication must be assigned before recording the event");
        }
        communicationType = communication.type();
        communicationAudience = communication.audience();
        communicationSubject = communication.subject();
        communicationReference = communication.reference();
    }

    private AuditLog(
            String action,
            String entityType,
            String entityId,
            Instant createdAt
    ) {
        this.action = requireValidText(action, "action", 100);
        this.entityType = requireValidText(entityType, "entityType", 100);
        this.entityId = requireValidText(entityId, "entityId", 128);

        this.createdAt = Objects.requireNonNull(
                createdAt,
                "createdAt must not be null"
        );
    }


    public static AuditLog createSystemEvent(
            String action,
            String entityType,
            String entityId,
            Instant occurredAt
    ) {
        return new AuditLog(
                action,
                entityType,
                entityId,
                occurredAt
        );
    }

    public static AuditLog createSystemEvent(
            String action,
            String entityType,
            String entityId,
            Instant occurredAt,
            Map<String, String> oldState,
            Map<String, String> newState,
            String reason
    ) {
        AuditLog event = createSystemEvent(
                action,
                entityType,
                entityId,
                occurredAt
        );

        event.assignHistoricalDetails(oldState, newState, reason);
        return event;
    }

    public static AuditLog createActorEvent(
            UUID actorId,
            String actorRole,
            UUID branchId,
            String action,
            String entityType,
            String entityId,
            Instant occurredAt
    ) {
        Objects.requireNonNull(actorId, "actorId must not be null");

        String validatedRole = requireNonBlank(
                actorRole,
                "actorRole"
        );

        if (!validatedRole.equals("CUSTOMER")
                && !validatedRole.equals("MANAGER")
                && !validatedRole.equals("ADMIN")) {
            throw new IllegalArgumentException(
                    "actorRole must be CUSTOMER, MANAGER or ADMIN"
            );
        }

        AuditLog event = new AuditLog(
                action,
                entityType,
                entityId,
                occurredAt
        );

        event.userAccountId = actorId;
        event.actorRole = validatedRole;
        event.branchId = branchId;

        return event;
    }

    public static AuditLog createActorEvent(
            UUID actorId,
            String actorRole,
            UUID branchId,
            String action,
            String entityType,
            String entityId,
            Instant occurredAt,
            Map<String, String> oldState,
            Map<String, String> newState,
            String reason
    ) {
        AuditLog event = createActorEvent(
                actorId,
                actorRole,
                branchId,
                action,
                entityType,
                entityId,
                occurredAt
        );

        event.assignHistoricalDetails(oldState, newState, reason);

        return event;
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
        return value.trim();
    }

    private static String requireValidText(
            String value,
            String fieldName,
            int maxLength
    ) {
        String normalizedValue = requireNonBlank(value, fieldName);

        if (normalizedValue.codePointCount(0, normalizedValue.length())
                > maxLength) {
            throw new IllegalArgumentException(
                    fieldName + " must not exceed "
                            + maxLength + " characters"
            );
        }

        return normalizedValue;
    }

    private void assignHistoricalDetails(
            Map<String, String> oldState,
            Map<String, String> newState,
            String reason
    ) {
        this.oldState = AuditStatePolicy.validateAndCopy(oldState);

        this.newState = AuditStatePolicy.validateAndCopy(newState);

        this.reason = reason;
    }
}
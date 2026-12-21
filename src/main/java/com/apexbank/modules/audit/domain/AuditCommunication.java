package com.apexbank.modules.audit.domain;

import com.apexbank.shared.notification.NotificationType;
import java.util.Objects;
import java.util.UUID;

/** Typed audience and reference for a committed business outcome. Contains only internal identifiers. */
public record AuditCommunication(NotificationType type, Audience audience, UUID subject, UUID reference) {
    public AuditCommunication {
        Objects.requireNonNull(type);
        Objects.requireNonNull(audience);
        Objects.requireNonNull(reference);
        Objects.requireNonNull(subject);
    }

    public enum Audience { USER, CUSTOMER, ADMINS_AND_BRANCH_MANAGER }

    public static AuditCommunication user(NotificationType type, UUID user, UUID reference) {
        return new AuditCommunication(type, Audience.USER, user, reference);
    }

    public static AuditCommunication customer(NotificationType type, UUID customer, UUID reference) {
        return new AuditCommunication(type, Audience.CUSTOMER, customer, reference);
    }

    public static AuditCommunication fundingRequest(NotificationType type, UUID managerEmployeeId, UUID requestId) {
        return new AuditCommunication(type, Audience.ADMINS_AND_BRANCH_MANAGER, managerEmployeeId, requestId);
    }
}

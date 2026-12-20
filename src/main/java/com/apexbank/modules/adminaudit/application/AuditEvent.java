package com.apexbank.modules.adminaudit.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record AuditEvent(UUID auditLogId, UUID actorId, String role, UUID branchId, String entityType,
                         String entityId, String action, Instant createdAt) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Detail(AuditEvent event, Map<String, String> oldState, Map<String, String> newState, String reason) {}
}

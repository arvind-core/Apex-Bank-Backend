package com.apexbank.modules.adminaudit.application;

import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;

public record AuditFilters(UUID actorId, Role role, String entityType, String entityId, String action,
                           UUID branchId, Instant from, Instant to, Order sort) {

    public AuditFilters {
        validateText(entityType, 100);
        validateText(entityId, 128);
        validateText(action, 100);
        if (from != null && to != null && !from.isBefore(to) || actorId != null && role == Role.SYSTEM) {
            throw invalid();
        }
    }

    public enum Role { CUSTOMER, MANAGER, ADMIN, SYSTEM }
    public enum Order { ASC, DESC }

    public static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid audit parameters.");
    }

    private static void validateText(String value, int limit) {
        if (value != null && (value.isBlank() || value.codePointCount(0, value.length()) > limit
                || value.codePoints().anyMatch(point -> point == 0
                || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE))) {
            throw invalid();
        }
    }
}

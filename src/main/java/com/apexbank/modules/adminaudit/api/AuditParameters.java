package com.apexbank.modules.adminaudit.api;

import com.apexbank.modules.adminaudit.application.AuditFilters;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.util.MultiValueMap;

final class AuditParameters {
    static final Set<String> FILTERS = Set.of("actorId", "role", "entityType", "entityId", "action", "branchId",
            "from", "to", "sort");
    private static final Pattern OFFSET_INSTANT = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})");

    private AuditParameters() {}

    static void validateQuery(MultiValueMap<String, String> query, boolean search) {
        for (var entry : query.entrySet()) {
            String name = entry.getKey();
            if (!search || !(FILTERS.contains(name) || "page".equals(name) || "pageSize".equals(name))
                    || entry.getValue().size() != 1 || entry.getValue().getFirst().isBlank()) {
                throw AuditFilters.invalid();
            }
        }
    }

    static AuditFilters filters(Function<String, String> value) {
        try {
            String role = value.apply("role");
            String order = value.apply("sort");
            return new AuditFilters(id(value.apply("actorId")), role == null ? null : AuditFilters.Role.valueOf(role),
                    value.apply("entityType"), value.apply("entityId"), value.apply("action"),
                    id(value.apply("branchId")), instant(value.apply("from")), instant(value.apply("to")),
                    order == null ? AuditFilters.Order.DESC : AuditFilters.Order.valueOf(order));
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw AuditFilters.invalid();
        }
    }

    static UUID id(String input) {
        if (input == null) {
            return null;
        }
        try {
            UUID id = UUID.fromString(input);
            if (id.toString().equalsIgnoreCase(input)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the same sanitized error for every invalid UUID.
        }
        throw AuditFilters.invalid();
    }

    static int pageNumber(String value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (!value.matches("[0-9]{1,4}")) {
            throw AuditFilters.invalid();
        }
        return Integer.parseInt(value);
    }

    private static Instant instant(String value) {
        if (value == null) {
            return null;
        }
        if (!OFFSET_INSTANT.matcher(value).matches() || value.startsWith("0000-")) {
            throw AuditFilters.invalid();
        }
        return OffsetDateTime.parse(value).toInstant();
    }
}

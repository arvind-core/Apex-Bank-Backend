package com.apexbank.modules.audit.domain;

import java.util.Map;
import java.util.Set;

public final class AuditStatePolicy {

    private static final Set<String> ALLOWED_STATUSES = Set.of(
            "ACTIVE",
            "INACTIVE",
            "LOCKED",
            "DEACTIVATION_SCHEDULED"
    );

    private AuditStatePolicy() {
    }

    public static Map<String, String> validateAndCopy(
            Map<String, String> state
    ) {
        if (state == null) {
            return null;
        }

        if (state.size() != 1 || !state.containsKey("status")) {
            throw new IllegalArgumentException("Unsupported audit state fields");
        }

        String status = state.get("status");

        if (status == null || !ALLOWED_STATUSES.contains(status)) {
            throw new IllegalArgumentException(
                    "Unsupported audit status"
            );
        }

        return Map.of("status", status);
    }
}

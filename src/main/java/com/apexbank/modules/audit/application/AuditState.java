package com.apexbank.modules.audit.application;

import com.apexbank.modules.audit.domain.AuditStatePolicy;
import java.util.Map;

public final class AuditState {

    private final Map<String, String> values;

    private AuditState(Map<String, String> values) {
        this.values = AuditStatePolicy.validateAndCopy(values);
    }

    public static AuditState status(String status) {
        if (status == null) {
            throw new IllegalArgumentException(
                    "status must not be null"
            );
        }

        return new AuditState(Map.of("status", status));
    }

    Map<String, String> asMap() {
        return values;
    }
}

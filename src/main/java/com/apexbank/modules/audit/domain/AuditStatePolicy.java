package com.apexbank.modules.audit.domain;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class AuditStatePolicy {

    private static final Pattern CENTRAL_LEDGER_BALANCE = Pattern.compile("(?:0|[1-9][0-9]{0,16})\\.[0-9]{2}");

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

        if (state.size() == 1 && state.containsKey("centralLedgerBalance")) {
            String balance = state.get("centralLedgerBalance");
            if (balance == null || !CENTRAL_LEDGER_BALANCE.matcher(balance).matches()) {
                throw new IllegalArgumentException("Invalid Central Ledger audit balance");
            }
            return Map.of("centralLedgerBalance", balance);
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

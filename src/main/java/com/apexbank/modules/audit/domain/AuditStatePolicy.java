package com.apexbank.modules.audit.domain;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class AuditStatePolicy {

    private static final Pattern CENTRAL_LEDGER_BALANCE = Pattern.compile("(?:0|[1-9][0-9]{0,16})\\.[0-9]{2}");
    private static final String UUID_TEXT = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final Set<String> BRANCH_CREATION_FIELDS = Set.of("managerId", "assignmentId",
            "transactionReference", "initialBranchFunding", "centralLedgerBalance");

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

        if (state.keySet().equals(BRANCH_CREATION_FIELDS)) {
            if (!matches(state.get("managerId"), UUID_TEXT) || !matches(state.get("assignmentId"), UUID_TEXT)
                    || !matches(state.get("transactionReference"), "FT-" + UUID_TEXT)
                    || !matches(state.get("initialBranchFunding"), CENTRAL_LEDGER_BALANCE.pattern())
                    || "0.00".equals(state.get("initialBranchFunding"))
                    || !matches(state.get("centralLedgerBalance"), CENTRAL_LEDGER_BALANCE.pattern())) {
                throw new IllegalArgumentException("Invalid branch creation audit state");
            }
            return Map.copyOf(state);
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

    private static boolean matches(String value, String pattern) {
        return value != null && value.matches(pattern);
    }
}

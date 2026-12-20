package com.apexbank.modules.audit.domain;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class AuditStatePolicy {

    private static final Pattern CENTRAL_LEDGER_BALANCE = Pattern.compile("(?:0|[1-9][0-9]{0,16})\\.[0-9]{2}");
    private static final String UUID_TEXT = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final Set<String> BRANCH_CREATION_FIELDS = Set.of("managerId", "assignmentId",
            "transactionReference", "initialBranchFunding", "centralLedgerBalance");

    private static final Set<String> ACCOUNT_OPENING_FIELDS = Set.of("transactionReference", "accountType",
            "initialAccountFunding", "defaultPhoneUpiActivated");

    private static final Set<String> ALLOWED_STATUSES = Set.of(
            "ACTIVE",
            "BLOCKED",
            "INACTIVE",
            "LOCKED",
            "DEACTIVATION_SCHEDULED",
            "SUSPENDED",
            "CLOSURE_COOLING",
            "ISSUED",
            "EXPIRED",
            "REPLACED",
            "PERMANENTLY_UNUSABLE",
            "CLOSED",
            "OPEN",
            "BILLED",
            "PARTIAL",
            "PAID",
            "OVERDUE",
            "ALREADY_PAID",
            "NO_PAYMENT_ACCOUNT",
            "INVALID_PAYMENT_ACCOUNT",
            "INSUFFICIENT_FUNDS",
            "MISSED_WINDOW",
            "PENDING",
            "SCHEDULED",
            "PROCESSING",
            "COMPLETED",
            "FAILED",
            "APPROVED",
            "PENDING_REVIEW",
            "OFFER_PENDING",
            "ACCEPTED_AWAITING_FUNDS",
            "REJECTED",
            "DECLINED",
            "DISBURSED"
    );

    private static final Set<String> ADDITIONAL_SUMMARY_STATUSES =
            Set.of("SUCCESS", "REMOVED", "CANCELLED", "EFFECTIVE", "INVALIDATED");

    private AuditStatePolicy() {
    }

    public static boolean isSummaryStatus(String status) {
        return status != null && (ALLOWED_STATUSES.contains(status)
                || ADDITIONAL_SUMMARY_STATUSES.contains(status));
    }

    public static Map<String, String> validateAndCopy(
            Map<String, String> state
    ) {
        if (state == null) {
            return null;
        }

        if (state.keySet().equals(Set.of("customerId", "accountId", "status"))
                || state.keySet().equals(Set.of("customerId", "accountId", "status", "transactionReference"))) {
            if (!matches(state.get("customerId"), UUID_TEXT) || !matches(state.get("accountId"), UUID_TEXT)
                    || !Set.of("SUCCESS", "FAILED", "REMOVED").contains(state.get("status"))
                    || state.containsKey("transactionReference")
                        && !matches(state.get("transactionReference"), "FT-" + UUID_TEXT)) {
                throw new IllegalArgumentException("Invalid scheduled payment audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("scheduledAt"))) {
            if (!isInstant(state.get("scheduledAt"))) {
                throw new IllegalArgumentException("Invalid branch transfer slot");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("accountId", "destinationRevision"))) {
            if (!matches(state.get("accountId"), UUID_TEXT)
                    || !matches(state.get("destinationRevision"), "[1-9][0-9]{0,18}")) {
                throw new IllegalArgumentException("Invalid loan mandate audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("status", "transactionReference", "approvedAmount"))) {
            if (!"APPROVED".equals(state.get("status")) || !matches(state.get("transactionReference"), "FT-" + UUID_TEXT)
                    || !matches(state.get("approvedAmount"), CENTRAL_LEDGER_BALANCE.pattern())
                    || "0.00".equals(state.get("approvedAmount"))) {
                throw new IllegalArgumentException("Invalid branch funding approval audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("customerId", "offerId", "approvedAmount", "validTill", "status"))) {
            if (!matches(state.get("customerId"), UUID_TEXT) || !matches(state.get("offerId"), UUID_TEXT)
                    || !matches(state.get("approvedAmount"), CENTRAL_LEDGER_BALANCE.pattern())
                    || !isInstant(state.get("validTill")) || !"OFFER_PENDING".equals(state.get("status"))) {
                throw new IllegalArgumentException("Invalid loan offer audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("version", "status"))) {
            if (!matches(state.get("version"), "[1-9][0-9]{0,18}")
                    || !Set.of("ACTIVE", "INACTIVE").contains(state.get("status"))) {
                throw new IllegalArgumentException("Invalid loan product audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("accountId"))) {
            if (!matches(state.get("accountId"), UUID_TEXT)) {
                throw new IllegalArgumentException("Invalid default UPI destination audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("onlineEnabled", "internationalEnabled"))) {
            if (!matches(state.get("onlineEnabled"), "true|false")
                    || !matches(state.get("internationalEnabled"), "true|false")) {
                throw new IllegalArgumentException("Invalid debit-card control audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("cardId", "limitType", "status", "limitAmount"))) {
            if (!matches(state.get("cardId"), UUID_TEXT)
                    || !matches(state.get("limitType"), "(DOMESTIC|INTERNATIONAL)_(PER_TRANSACTION|MONTHLY)")
                    || !Set.of("EFFECTIVE", "PENDING", "APPROVED", "REJECTED", "INVALIDATED").contains(state.get("status"))
                    || !matches(state.get("limitAmount"), CENTRAL_LEDGER_BALANCE.pattern())) {
                throw new IllegalArgumentException("Invalid debit-card limit audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("accountId", "status"))) {
            if (!matches(state.get("accountId"), UUID_TEXT)
                    || !Set.of("PENDING", "APPROVED", "REJECTED", "CANCELLED").contains(state.get("status"))) {
                throw new IllegalArgumentException("Invalid closure request audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("branchName", "branchAddress"))) {
            if (!isOperationalText(state.get("branchName"), 150) || !isOperationalText(state.get("branchAddress"), 255)) {
                throw new IllegalArgumentException("Invalid branch operational audit state");
            }
            return Map.copyOf(state);
        }

        if (state.keySet().equals(Set.of("managerId", "assignmentId"))) {
            if (!matches(state.get("managerId"), UUID_TEXT) || !matches(state.get("assignmentId"), UUID_TEXT)) {
                throw new IllegalArgumentException("Invalid Manager assignment audit state");
            }
            return Map.copyOf(state);
        }
        if (state.keySet().equals(Set.of("status", "scheduleId", "deactivationDeadline"))) {
            if (!"DEACTIVATION_SCHEDULED".equals(state.get("status")) || !matches(state.get("scheduleId"), UUID_TEXT)
                    || !isInstant(state.get("deactivationDeadline"))) {
                throw new IllegalArgumentException("Invalid Manager schedule audit state");
            }
            return Map.copyOf(state);
        }
        if (state.keySet().equals(Set.of("status", "accountStatus"))) {
            String accountStatus = state.get("accountStatus");
            if (!"INACTIVE".equals(state.get("status"))
                    || (!"INACTIVE".equals(accountStatus) && !"LOCKED".equals(accountStatus))) {
                throw new IllegalArgumentException("Invalid Manager deactivation audit state");
            }
            return Map.copyOf(state);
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

        if (state.keySet().equals(ACCOUNT_OPENING_FIELDS)) {
            if (!matches(state.get("transactionReference"), "FT-" + UUID_TEXT)
                    || !matches(state.get("accountType"), "SAVINGS|CURRENT")
                    || !matches(state.get("initialAccountFunding"), CENTRAL_LEDGER_BALANCE.pattern())
                    || "0.00".equals(state.get("initialAccountFunding"))
                    || !matches(state.get("defaultPhoneUpiActivated"), "true|false")) {
                throw new IllegalArgumentException("Invalid account opening audit state");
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

    private static boolean isInstant(String value) {
        if (value == null) {
            return false;
        }
        try {
            return Instant.parse(value).toString().equals(value);
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static boolean isOperationalText(String value, int limit) {
        return value != null && !value.isBlank() && value.length() <= limit
                && value.codePoints().noneMatch(point -> Character.isISOControl(point)
                || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE);
    }
}

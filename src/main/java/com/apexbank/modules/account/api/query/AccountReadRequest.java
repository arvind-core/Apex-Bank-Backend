package com.apexbank.modules.account.api.query;

import com.apexbank.modules.account.application.query.AccountListQuery;
import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.shared.exception.ApexBankException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;

final class AccountReadRequest {
    private static final Set<String> FILTERS = Set.of("status", "accountType", "page", "pageSize");
    private static final Pattern UNSIGNED = Pattern.compile("[0-9]{1,10}");

    private AccountReadRequest() {}

    static AccountListQuery list(MultiValueMap<String, String> input) {
        if (!FILTERS.containsAll(input.keySet()) || input.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        try {
            String status = input.getFirst("status");
            String type = input.getFirst("accountType");
            return new AccountListQuery(status == null ? null : Status.valueOf(status),
                    type == null ? null : AccountType.valueOf(type),
                    number(input.getFirst("page"), 0), number(input.getFirst("pageSize"), 20));
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    static UUID details(String accountId, MultiValueMap<String, String> input) {
        if (!input.isEmpty()) {
            throw invalid();
        }
        try {
            UUID id = UUID.fromString(accountId);
            if (id.toString().equalsIgnoreCase(accountId)) {
                return id;
            }
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        throw invalid();
    }

    private static int number(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!UNSIGNED.matcher(value).matches()) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account query.");
    }
}

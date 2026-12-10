package com.apexbank.modules.finance.api.central;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

import com.apexbank.modules.finance.application.central.ReadCentralLedger;
import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;

final class MovementQueryParameters {
    private static final Set<String> ALLOWED = Set.of("page", "pageSize", "type", "from", "to", "sort");
    private static final Pattern UNSIGNED = Pattern.compile("[0-9]{1,10}");
    private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private MovementQueryParameters() {
    }

    static ReadCentralLedger.MovementQuery parse(MultiValueMap<String, String> parameters) {
        if (!ALLOWED.containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(v -> v.size() != 1)) {
            throw invalid();
        }
        var type = movementType(parameters.getFirst("type"));
        String sort = parameters.getFirst("sort");
        boolean ascending = switch (sort == null ? "transactionAt,desc" : sort) {
            case "transactionAt,desc" -> false;
            case "transactionAt,asc" -> true;
            default -> throw invalid();
        };
        return new ReadCentralLedger.MovementQuery(number(parameters.getFirst("page"), 0),
                number(parameters.getFirst("pageSize"), 20), date(parameters.getFirst("from")),
                date(parameters.getFirst("to")), ascending, type);
    }

    private static ReadCentralLedger.MovementType movementType(String input) {
        if (input == null) {
            return null;
        }
        try {
            return ReadCentralLedger.MovementType.valueOf(input);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    static void requireEmpty(MultiValueMap<String, String> parameters) {
        if (!parameters.isEmpty()) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                    "This Central Ledger endpoint does not accept query parameters.");
        }
    }

    private static int number(String input, int defaultValue) {
        if (input == null) {
            return defaultValue;
        }
        if (!UNSIGNED.matcher(input).matches()) {
            throw invalid();
        }
        try {
            return Integer.parseInt(input);
        } catch (NumberFormatException exception) {
            throw invalid();
        }
    }

    private static LocalDate date(String input) {
        if (input == null) {
            return null;
        }
        if (!ISO_DATE.matcher(input).matches() || input.startsWith("0000")) {
            throw invalid();
        }
        try {
            return LocalDate.parse(input);
        } catch (DateTimeParseException exception) {
            throw invalid();
        }
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid movement parameters.");
    }
}

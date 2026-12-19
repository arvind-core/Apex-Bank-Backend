package com.apexbank.modules.organization.api.funding;

import com.apexbank.modules.finance.application.central.ReadBranchMovements;
import com.apexbank.modules.organization.application.funding.BranchFundingViews.Query;
import com.apexbank.modules.organization.application.funding.DecideBranchFunding.Decision;
import com.apexbank.modules.organization.domain.funding.BranchFundingRequest.Status;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class FundingRequestInput {
    private static final Set<String> BRANCH_FILTERS = Set.of("page", "pageSize", "sort", "status", "from", "to");
    private static final Set<String> ADMIN_FILTERS = Set.of("page", "pageSize", "sort", "status", "from", "to", "branchId");

    private static final Set<String> MOVEMENT_FILTERS =
            Set.of("page", "pageSize", "sort", "movementType", "from", "until");

    private FundingRequestInput() {}

    static Create readCreate(JsonMapper mapper, InputStream input) {
        JsonNode body = readObject(mapper, input, Set.of("requestedAmount", "reason"));
        return new Create(amount(body, "requestedAmount"), optionalReason(body));
    }

    static Decide readDecision(JsonMapper mapper, InputStream input) {
        JsonNode body = readObject(mapper, input, Set.of("decision", "approvedAmount", "reason"));
        if (!body.path("decision").isString()) {
            throw invalid();
        }
        Decision decision;
        try {
            decision = Decision.valueOf(body.get("decision").stringValue());
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
        if (decision == Decision.REJECT && body.has("approvedAmount")) {
            throw invalid();
        }
        return new Decide(decision, decision == Decision.APPROVE ? amount(body, "approvedAmount") : null,
                optionalReason(body));
    }

    private static JsonNode readObject(JsonMapper mapper, InputStream input, Set<String> fields) {
        JsonNode body;
        try {
            body = mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
        } catch (JacksonException malformed) {
            throw new ApexBankException("MALFORMED_REQUEST_BODY", HttpStatus.BAD_REQUEST, "Request body is missing or malformed.");
        }
        if (body == null || !body.isObject() || !fields.containsAll(body.propertyNames())) {
            throw invalid();
        }
        return body;
    }

    private static BigDecimal amount(JsonNode body, String field) {
        if (!body.path(field).isNumber()) {
            throw invalid();
        }
        return body.get(field).decimalValue();
    }

    private static String optionalReason(JsonNode body) {
        var reason = body.path("reason");
        if (reason.isMissingNode() || reason.isNull()) {
            return null;
        }
        if (!reason.isString()) {
            throw invalid();
        }
        return reason.stringValue();
    }

    static Query page(MultiValueMap<String, String> input, boolean admin) {
        if (!(admin ? ADMIN_FILTERS : BRANCH_FILTERS).containsAll(input.keySet())
                || input.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        String sort = input.getFirst("sort");
        boolean ascending = "createdAt,asc".equals(sort);
        if (sort != null && !ascending && !"createdAt,desc".equals(sort)) {
            throw invalid();
        }
        try {
            String status = input.getFirst("status");
            String branch = input.getFirst("branchId");
            return new Query(number(input.getFirst("page"), 0), number(input.getFirst("pageSize"), 20),
                    branch == null ? null : id(branch), status == null ? null : Status.valueOf(status),
                    date(input.getFirst("from")), date(input.getFirst("to")), ascending);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw invalid();
        }
    }

    static ReadBranchMovements.Query movements(MultiValueMap<String, String> input) {
        if (!MOVEMENT_FILTERS.containsAll(input.keySet()) || input.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        String sort = input.getFirst("sort");
        boolean ascending = "transactionAt,asc".equals(sort);
        if (sort != null && !ascending && !"transactionAt,desc".equals(sort)) {
            throw invalid();
        }
        try {
            String type = input.getFirst("movementType");
            return new ReadBranchMovements.Query(number(input.getFirst("page"), 0), number(input.getFirst("pageSize"), 20),
                    type == null ? null : ReadBranchMovements.Type.valueOf(type), date(input.getFirst("from")),
                    date(input.getFirst("until")), ascending);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw invalid();
        }
    }

    static UUID id(String input) {
        try {
            UUID id = UUID.fromString(input);
            if (id.toString().equalsIgnoreCase(input)) {
                return id;
            }
        } catch (IllegalArgumentException invalid) {
            throw invalid();
        }
        throw invalid();
    }

    static String idempotencyKey(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        return keys.size() == 1 ? keys.getFirst() : null;
    }

    static void requireEmpty(MultiValueMap<String, String> input) {
        if (!input.isEmpty()) {
            throw invalid();
        }
    }

    private static int number(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,4}")) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    private static LocalDate date(String value) {
        return value == null ? null : LocalDate.parse(value);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid funding request input.");
    }

    record Decide(Decision decision, BigDecimal approvedAmount, String reason) {
        @Override public String toString() { return "Decide[REDACTED]"; }
    }

    record Create(BigDecimal requestedAmount, String reason) {
        @Override public String toString() { return "Create[REDACTED]"; }
    }
}

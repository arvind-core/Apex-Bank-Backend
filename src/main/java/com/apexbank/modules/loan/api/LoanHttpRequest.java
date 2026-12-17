package com.apexbank.modules.loan.api;

import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

final class LoanHttpRequest {
    private LoanHttpRequest() {}

    static JsonNode read(JsonMapper json, HttpServletRequest request, InputStream input, Set<String> fields) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        try {
            JsonNode body = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).readTree(input);
            if (body != null && body.isObject() && fields.containsAll(body.propertyNames())
                    && body.valueStream().noneMatch(JsonNode::isNull)) {
                return body;
            }
        } catch (JacksonException invalidBody) {
            // Do not echo client data in problem details.
        }
        throw invalid();
    }

    static String text(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isString()) {
            throw invalid();
        }
        return value.stringValue();
    }

    static BigDecimal decimal(JsonNode body, String field, int scale) {
        JsonNode value = body.path(field);
        if (!value.isNumber() || value.decimalValue().scale() > scale) {
            throw invalid();
        }
        return value.decimalValue();
    }

    static int integer(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw invalid();
        }
        return value.intValue();
    }

    static long longValue(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            throw invalid();
        }
        return value.longValue();
    }

    static Boolean optionalFlag(JsonNode body, String field) {
        JsonNode value = body.path(field);
        if (value.isMissingNode()) {
            return null;
        }
        if (!value.isBoolean()) {
            throw invalid();
        }
        return value.booleanValue();
    }

    static UUID uuid(String value) {
        try {
            var id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException malformed) {
            // The validation error is intentionally independent of the input.
        }
        throw invalid();
    }

    static UUID optionalUuid(JsonNode body, String field) {
        return body.has(field) ? uuid(text(body, field)) : null;
    }

    static String key(HttpServletRequest request) {
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        return keys.size() == 1 ? keys.getFirst() : null;
    }

    static void filters(MultiValueMap<String, String> params, Set<String> allowed) {
        if (params.entrySet().stream().anyMatch(entry -> entry.getValue().size() != 1 || !allowed.contains(entry.getKey()))) {
            throw invalid();
        }
    }

    static int pageValue(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,5}")) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid loan request.");
    }
}

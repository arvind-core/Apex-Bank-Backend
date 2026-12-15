package com.apexbank.modules.card.api;

import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class DebitCardRequest {
    private DebitCardRequest() {}

    static JsonNode read(JsonMapper json, HttpServletRequest request, InputStream input, Set<String> fields,
                         boolean allowEmpty) throws IOException {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        var stream = new PushbackInputStream(input);
        int first = stream.read();
        if (first == -1 && allowEmpty) {
            return json.createObjectNode();
        }
        if (first != -1) {
            stream.unread(first);
        }
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(stream);
            if (body != null && body.isObject() && fields.containsAll(body.propertyNames())) {
                return body;
            }
        } catch (JacksonException invalidBody) {
            // Keep potentially sensitive request text out of the response.
        }
        throw invalid();
    }

    static String text(JsonNode body, String field) {
        var value = body.path(field);
        if (!value.isString()) {
            throw invalid();
        }
        return value.stringValue();
    }

    static String optionalText(JsonNode body, String field) {
        return body.hasNonNull(field) ? text(body, field) : null;
    }

    static Boolean optionalBoolean(JsonNode body, String field) {
        var value = body.path(field);
        if (value.isMissingNode()) {
            return null;
        }
        if (!value.isBoolean()) {
            throw invalid();
        }
        return value.booleanValue();
    }

    static UUID optionalUuid(JsonNode body, String field) {
        return body.hasNonNull(field) ? uuid(text(body, field)) : null;
    }

    static BigDecimal amount(JsonNode body, String field) {
        var value = body.path(field);
        if (!value.isNumber()) {
            throw invalid();
        }
        return value.decimalValue();
    }

    static <T extends Enum<T>> T enumValue(Class<T> type, String value) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException invalidValue) {
            throw invalid();
        }
    }

    static String key(HttpServletRequest http) {
        var keys = Collections.list(http.getHeaders("Idempotency-Key"));
        return keys.size() == 1 ? keys.getFirst() : null;
    }

    static int integer(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,10}")) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    static LocalDate date(String value) {
        if (value == null) {
            return null;
        }
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || value.startsWith("0000")) {
            throw invalid();
        }
        return LocalDate.parse(value);
    }

    static UUID uuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException invalid) {
            // Reject noncanonical UUIDs without returning the input.
        }
        throw invalid();
    }

    static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid debit card request.");
    }
}

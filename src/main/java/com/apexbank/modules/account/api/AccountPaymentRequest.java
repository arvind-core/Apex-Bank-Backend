package com.apexbank.modules.account.api;

import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class AccountPaymentRequest {
    private AccountPaymentRequest() {}

    public static JsonNode payload(JsonMapper json, HttpServletRequest request, InputStream input, Set<String> allowed) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(input);
            if (body != null && body.isObject() && allowed.containsAll(body.propertyNames())) {
                return body;
            }
        } catch (JacksonException invalidBody) {
            throw invalid();
        }
        throw invalid();
    }

    public static JsonNode paymentPayload(JsonMapper json, HttpServletRequest request, InputStream input,
                                          Set<String> instruction, boolean quote, boolean upi) {
        if (quote) {
            return payload(json, request, input, instruction);
        }
        var allowed = new HashSet<>(instruction);
        allowed.add("quoteId");
        allowed.add("verificationChallengeId");
        if (upi) {
            allowed.add("upiPin");
        }
        return payload(json, request, input, allowed);
    }

    public static UUID quoteId(JsonNode body) {
        return body.has("quoteId") ? uuid(text(body, "quoteId")) : null;
    }

    public static String text(JsonNode body, String field) {
        String value = optionalText(body, field);
        if (value == null) {
            throw invalid();
        }
        return value;
    }

    public static String optionalText(JsonNode body, String field) {
        var node = body.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw invalid();
        }
        return node.stringValue();
    }

    public static UUID uuid(String value) {
        try {
            var id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            throw invalid();
        }
        throw invalid();
    }

    public static String number(JsonNode body, String field) {
        String value = text(body, field).strip();
        if (!value.matches("[0-9]{12}")) {
            throw invalid();
        }
        return value;
    }

    public static String ifsc(JsonNode body, String field) {
        String value = text(body, field).strip().toUpperCase(Locale.ROOT);
        if (!value.matches("[A-Z]{4}0[A-Z0-9]{6}")) {
            throw invalid();
        }
        return value;
    }

    public static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account payment request.");
    }
}

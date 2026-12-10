package com.apexbank.modules.auth.api.email;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.shared.exception.ApexBankException;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class CustomerEmailChangeRequest {
    private CustomerEmailChangeRequest() {}

    static Start start(JsonMapper json, InputStream input) {
        return new Start(requireBody(json, input, Set.of("newEmail")).get("newEmail").stringValue());
    }

    static Completion completion(JsonMapper json, InputStream input) {
        var body = requireBody(json, input, Set.of("email", "verificationChallengeId"));
        return new Completion(body.get("email").stringValue(),
                ChallengeReferenceParser.parse(body.get("verificationChallengeId").stringValue()));
    }

    private static JsonNode requireBody(JsonMapper json, InputStream input, Set<String> fields) {
        JsonNode body;
        try {
            body = json.readTree(input);
        } catch (JacksonException invalidJson) {
            throw invalidBody();
        }
        if (body == null || !body.isObject() || body.size() != fields.size()
                || !body.propertyNames().containsAll(fields)
                || !body.properties().stream().allMatch(field -> field.getValue().isString())) {
            throw invalidBody();
        }
        return body;
    }

    private static ApexBankException invalidBody() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid primary email change request.");
    }

    record Start(String newEmail) {
        @Override public String toString() { return "EmailChangeStart[REDACTED]"; }
    }

    record Completion(String email, UUID verificationChallengeId) {
        @Override public String toString() { return "EmailChangeCompletion[REDACTED]"; }
    }
}

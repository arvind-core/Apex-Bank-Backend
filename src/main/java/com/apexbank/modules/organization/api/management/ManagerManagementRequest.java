package com.apexbank.modules.organization.api.management;

import com.apexbank.shared.exception.ApexBankException;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record ManagerManagementRequest(String operation, String reason) {
    private static final int MAX_BODY_BYTES = 8192;

    static ManagerManagementRequest read(JsonMapper json, InputStream input, String operationField) {
        try {
            byte[] content = input.readNBytes(MAX_BODY_BYTES + 1);
            if (content.length > MAX_BODY_BYTES) {
                throw invalid();
            }
            JsonNode request = json.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(content);
            if (request == null || !request.isObject() || request.size() != 2) {
                throw invalid();
            }
            JsonNode operation = request.path(operationField);
            JsonNode reason = request.path("reason");
            if (!operation.isString() || !reason.isString()) {
                throw invalid();
            }
            return new ManagerManagementRequest(operation.stringValue(), reason.stringValue());
        } catch (IOException | JacksonException e) {
            throw invalid();
        }
    }

    static UUID uuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.toString().equalsIgnoreCase(value)) {
                return parsed;
            }
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        throw invalid();
    }

    static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid Manager management request.");
    }
}

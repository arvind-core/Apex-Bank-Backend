package com.apexbank.modules.organization.api.branch;

import com.apexbank.shared.exception.ApexBankException;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record BranchCreationRequest(String code, String name, String address, UUID managerId) {
    private static final int MAX_BODY_BYTES = 8192;

    static BranchCreationRequest read(JsonMapper json, InputStream input) {
        try {
            byte[] content = input.readNBytes(MAX_BODY_BYTES + 1);
            if (content.length > MAX_BODY_BYTES) {
                throw invalid();
            }
            JsonNode request = json.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(content);
            if (request == null || !request.isObject() || request.size() != 4) {
                throw invalid();
            }
            JsonNode location = request.path("location");
            if (!location.isObject() || location.size() != 1) {
                throw invalid();
            }
            String rawManager = text(request, "managerId");
            UUID manager = UUID.fromString(rawManager);
            if (!manager.toString().equalsIgnoreCase(rawManager)) {
                throw invalid();
            }
            return new BranchCreationRequest(text(request, "branchCode"), text(request, "name"),
                    text(location, "address"), manager);
        } catch (IOException | JacksonException | IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static String text(JsonNode parent, String field) {
        JsonNode value = parent.path(field);
        if (!value.isString()) {
            throw invalid();
        }
        return value.stringValue();
    }

    static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid branch creation request.");
    }
}

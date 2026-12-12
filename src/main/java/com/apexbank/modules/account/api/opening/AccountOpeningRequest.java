package com.apexbank.modules.account.api.opening;

import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.shared.exception.ApexBankException;
import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record AccountOpeningRequest(AccountType type, UUID branchId) {
    private static final int MAX_BODY_BYTES = 4096;

    static AccountOpeningRequest read(JsonMapper json, InputStream input) {
        try {
            byte[] content = input.readNBytes(MAX_BODY_BYTES + 1);
            if (content.length > MAX_BODY_BYTES) {
                throw invalid();
            }
            JsonNode request = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(content);
            if (request == null || !request.isObject() || request.size() != 2
                    || !request.path("accountType").isString() || !request.path("branchId").isString()) {
                throw invalid();
            }
            String rawBranch = request.path("branchId").stringValue();
            UUID branchId = UUID.fromString(rawBranch);
            if (!branchId.toString().equalsIgnoreCase(rawBranch)) {
                throw invalid();
            }
            return new AccountOpeningRequest(AccountType.valueOf(request.path("accountType").stringValue()), branchId);
        } catch (IOException | JacksonException | IllegalArgumentException exception) {
            throw invalid();
        }
    }

    static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid account opening request.");
    }
}

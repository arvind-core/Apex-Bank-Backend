package com.apexbank.modules.customer.api.profile;

import com.apexbank.shared.exception.ApexBankException;
import java.io.InputStream;
import java.util.Set;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record NicknameUpdateRequest(String nickname) {
    private static final Set<String> READ_ONLY_FIELDS = Set.of(
            "customerId", "userId", "userAccountId", "loginId", "fullName", "legalName", "dateOfBirth",
            "email", "primaryEmail", "mobileNumber", "phoneNumber", "address", "telegram", "telegramLinked",
            "telegramChatId", "profilePhoto", "profilePhotoObjectKey", "status", "accountStatus", "role", "roles",
            "authRevision", "createdAt", "updatedAt", "preferences", "password", "passwordHash"
    );

    static NicknameUpdateRequest parse(JsonMapper json, InputStream input) {
        JsonNode body;
        try {
            body = json.readTree(input);
        } catch (JacksonException invalidJson) {
            throw invalidRequest();
        }
        if (body == null || !body.isObject()) {
            throw invalidRequest();
        }

        for (String field : body.propertyNames()) {
            if (READ_ONLY_FIELDS.contains(field)) {
                throw new ApexBankException("FIELD_NOT_EDITABLE_DIRECTLY", HttpStatus.BAD_REQUEST,
                        "The request contains a field that cannot be edited directly.");
            }
        }

        JsonNode nickname = body.get("nickname");
        if (body.size() != 1 || nickname == null || (!nickname.isNull() && !nickname.isString())) {
            throw invalidRequest();
        }
        return new NicknameUpdateRequest(nickname.isNull() ? null : nickname.stringValue());
    }

    private static ApexBankException invalidRequest() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid nickname update request.");
    }

    @Override
    public String toString() {
        return "NicknameUpdateRequest[REDACTED]";
    }
}

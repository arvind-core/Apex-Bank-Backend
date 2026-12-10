package com.apexbank.modules.customer.api.profile;

import com.apexbank.shared.exception.ApexBankException;
import java.io.InputStream;
import java.util.function.Supplier;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class CustomerPatchBody {
    private CustomerPatchBody() {}

    static JsonNode readObject(JsonMapper json, InputStream input, Supplier<ApexBankException> invalidRequest) {
        JsonNode body;
        try {
            body = json.readTree(input);
        } catch (JacksonException invalidJson) {
            throw invalidRequest.get();
        }
        if (body == null || !body.isObject()) {
            throw invalidRequest.get();
        }
        return body;
    }
}

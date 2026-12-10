package com.apexbank.modules.finance.api.central;

import java.io.InputStream;
import java.math.BigDecimal;

import com.apexbank.shared.exception.ApexBankException;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record InjectionRequest(BigDecimal amount, String reason) {
    static InjectionRequest read(JsonMapper json, InputStream input) {
        try {
            JsonNode body = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(input);
            if (body == null || !body.isObject() || body.size() != 2) {
                throw invalid();
            }
            JsonNode amount = body.get("amount");
            JsonNode reason = body.get("reason");
            if (amount == null || !amount.isNumber() || reason == null || !reason.isString()) {
                throw invalid();
            }
            return new InjectionRequest(amount.decimalValue(), reason.stringValue());
        } catch (JacksonException | ArithmeticException exception) {
            throw invalid();
        }
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid fund injection request.");
    }

    @Override
    public String toString() {
        return "InjectionRequest[REDACTED]";
    }
}

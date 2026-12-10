package com.apexbank.modules.customer.api.profile;

import com.apexbank.shared.exception.ApexBankException;
import java.io.InputStream;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record PreferencesUpdateRequest(Boolean marketingEmailEnabled, Boolean nonCriticalTelegramEnabled) {

    static PreferencesUpdateRequest parse(JsonMapper json, InputStream input) {
        var body = CustomerPatchBody.readObject(json, input, PreferencesUpdateRequest::invalidRequest);
        Boolean marketing = null;
        Boolean telegram = null;
        for (var property : body.properties()) {
            switch (property.getKey()) {
                case "marketingEmailEnabled" -> marketing = requireBoolean(property.getValue());
                case "nonCriticalTelegramEnabled" -> telegram = requireBoolean(property.getValue());
                case "criticalNotificationsEnabled", "securityNotificationsEnabled", "financialNotificationsEnabled",
                        "criticalSecurityNotificationsEnabled", "criticalFinancialNotificationsEnabled" ->
                        throw new ApexBankException("PREFERENCE_NOT_EDITABLE", HttpStatus.BAD_REQUEST,
                                "The request contains a preference that cannot be edited.");
                default -> throw invalidRequest();
            }
        }
        if (marketing == null && telegram == null) {
            throw invalidRequest();
        }
        return new PreferencesUpdateRequest(marketing, telegram);
    }

    private static boolean requireBoolean(JsonNode value) {
        if (!value.isBoolean()) {
            throw invalidRequest();
        }
        return value.booleanValue();
    }

    private static ApexBankException invalidRequest() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST,
                "Invalid customer preferences update request.");
    }

    @Override
    public String toString() {
        return "PreferencesUpdateRequest[REDACTED]";
    }
}

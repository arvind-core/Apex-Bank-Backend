package com.apexbank.modules.organization.api.query;

import java.io.IOException;
import java.io.InputStream;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

record BranchDetailsPatch(String name, String address) {
    private static final int MAX_BODY_BYTES = 8192;

    static BranchDetailsPatch read(JsonMapper json, InputStream input) {
        try {
            byte[] bytes = input.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw OrganizationRequest.invalid();
            }
            JsonNode body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
            if (body == null || !body.isObject() || body.size() < 1 || body.size() > 2) {
                throw OrganizationRequest.invalid();
            }
            JsonNode name = body.get("name");
            JsonNode location = body.get("location");
            int recognized = (name == null ? 0 : 1) + (location == null ? 0 : 1);
            if (recognized != body.size() || (name != null && !name.isString())) {
                throw OrganizationRequest.invalid();
            }
            String address = null;
            if (location != null) {
                if (!location.isObject() || location.size() != 1 || !location.path("address").isString()) {
                    throw OrganizationRequest.invalid();
                }
                address = location.path("address").stringValue();
            }
            return new BranchDetailsPatch(name == null ? null : name.stringValue(), address);
        } catch (IOException | JacksonException exception) {
            throw OrganizationRequest.invalid();
        }
    }
}

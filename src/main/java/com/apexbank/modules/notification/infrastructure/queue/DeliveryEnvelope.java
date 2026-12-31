package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.util.Map;
import java.util.UUID;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class DeliveryEnvelope {
    static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private DeliveryEnvelope() {}

    static String encode(Channel channel, Receipt receipt) {
        return JSON.writeValueAsString(Map.of("version", 1, "channel", channel.name(),
                "deliveryId", receipt.deliveryId().toString(), "leaseOwner", receipt.leaseOwner().toString()));
    }

    static Receipt decode(String body, Channel channel) {
        if (body.length() > 256) {
            throw invalid();
        }
        try {
            return decode(JSON.readTree(body), channel);
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    static Receipt decode(byte[] body, Channel channel) {
        if (body.length > 256) {
            throw invalid();
        }
        try {
            return decode(JSON.readTree(body), channel);
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static Receipt decode(JsonNode value, Channel channel) {
        if (value == null || !value.isObject() || value.size() != 4
                || !value.path("version").isIntegralNumber() || !value.path("version").canConvertToInt()
                || value.path("version").intValue() != 1
                || !value.path("channel").isString()
                || !channel.name().equals(value.path("channel").asText())) {
            throw invalid();
        }
        return new Receipt(uuid(value.path("deliveryId")), uuid(value.path("leaseOwner")));
    }

    private static UUID uuid(JsonNode node) {
        if (!node.isString()) {
            throw invalid();
        }
        String input = node.asText();
        UUID id = UUID.fromString(input);
        if (!id.toString().equals(input)) {
            throw invalid();
        }
        return id;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid notification delivery envelope");
    }
}

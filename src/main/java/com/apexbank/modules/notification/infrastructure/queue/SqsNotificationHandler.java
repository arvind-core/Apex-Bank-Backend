package com.apexbank.modules.notification.infrastructure.queue;

import com.apexbank.shared.scheduling.Production;
import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.apexbank.ApexBankBackendApplication;
import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationDelivery.Receipt;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.function.BiPredicate;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.JsonNode;

abstract class SqsNotificationHandler implements RequestStreamHandler {
    private static final int MAX_BYTES = 6 * 1024 * 1024;
    private static final int MIN_REMAINING_MS = 30_000;
    private final Channel channel;
    private final String queueProperty;
    private final String injectedQueue;
    private final BiPredicate<Channel, Receipt> receiver;
    private ConfigurableApplicationContext application;

    SqsNotificationHandler(Channel channel) {
        this(channel, null, null);
    }

    SqsNotificationHandler(Channel channel, String queue, BiPredicate<Channel, Receipt> receiver) {
        this.channel = channel;
        this.queueProperty = "apexbank.notification.aws." + channel.name().toLowerCase(java.util.Locale.ROOT) + "-queue-arn";
        this.injectedQueue = queue;
        this.receiver = receiver;
    }

    @Override
    public final void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        byte[] payload = input.readNBytes(MAX_BYTES + 1);
        if (payload.length > MAX_BYTES || context == null) {
            throw invalidEvent();
        }
        JsonNode records;
        try {
            var event = DeliveryEnvelope.JSON.readTree(payload);
            if (event == null) {
                throw invalidEvent();
            }
            records = event.path("Records");
        } catch (tools.jackson.core.JacksonException invalid) {
            throw invalidEvent();
        }
        if (!records.isArray() || records.size() > 10) {
            throw invalidEvent();
        }

        // Lambda cannot report partial failures without real, distinct SQS item identifiers.
        var identifiers = new HashSet<String>();
        for (var record : records) {
            var id = record.path("messageId");
            if (!id.isString() || id.asText().isBlank() || id.asText().length() > 128 || !identifiers.add(id.asText())) {
                throw invalidEvent();
            }
        }
        String queue = expectedQueue();
        var failures = new ArrayList<Map<String, String>>();
        for (var record : records) {
            if (context.getRemainingTimeInMillis() < MIN_REMAINING_MS || Thread.currentThread().isInterrupted()
                    || !process(record, queue, context)) {
                failures.add(Map.of("itemIdentifier", record.path("messageId").asText()));
            }
        }
        output.write(DeliveryEnvelope.JSON.writeValueAsBytes(Map.of("batchItemFailures", failures)));
    }

    private boolean process(JsonNode record, String queue, Context context) {
        if (!"aws:sqs".equals(record.path("eventSource").asText())
                || !queue.equals(record.path("eventSourceARN").asText()) || !record.path("body").isString()) {
            return false;
        }
        try {
            var receipt = DeliveryEnvelope.decode(record.path("body").asText(), channel);
            if (receiver != null) {
                return receiver.test(channel, receipt);
            }
            var delivery = app(context).getBean(NotificationDelivery.class);
            return context.getRemainingTimeInMillis() >= MIN_REMAINING_MS && delivery.acknowledgeQueued(channel, receipt);
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private String expectedQueue() {
        if (injectedQueue != null) {
            return injectedQueue;
        }
        var environment = new StandardEnvironment();
        String queue = awsProperty(environment, queueProperty);
        if ((!Production.enabled(environment) && !environment.matchesProfiles("(local | test) & !prod"))
                || !"true".equalsIgnoreCase(awsProperty(environment, "apexbank.notification.aws.consumer-enabled"))
                || channel == Channel.TELEGRAM && !"true".equalsIgnoreCase(environment.getProperty(
                        "apexbank.notification.telegram-delivery-enabled",
                        environment.getProperty("NOTIFICATION_TELEGRAM_DELIVERY_ENABLED", "")))
                || !queue.matches("arn:aws(?:-[a-z]+)*:sqs:[a-z0-9-]+:[0-9]{12}:[A-Za-z0-9_-]{1,80}")
                || queue.equals(awsProperty(environment, "apexbank.notification.aws."
                        + (channel == Channel.EMAIL ? "telegram" : "email") + "-queue-arn"))) {
            throw new IllegalStateException("Notification SQS consumer is disabled or missing its distinct queue");
        }
        return queue;
    }

    private static String awsProperty(StandardEnvironment environment, String property) {
        String alias = property.substring("apexbank.".length()).toUpperCase(java.util.Locale.ROOT)
                .replace('.', '_').replace('-', '_');
        return environment.getProperty(property, environment.getProperty(alias, ""));
    }

    private synchronized ConfigurableApplicationContext app(Context context) {
        if (application == null) {
            if (context.getRemainingTimeInMillis() < 45_000) {
                throw new IllegalStateException("Insufficient time to initialize the notification worker");
            }
            application = new SpringApplicationBuilder(ApexBankBackendApplication.class)
                    .web(WebApplicationType.NONE)
                    .properties(Map.of("spring.datasource.hikari.data-source-properties[connectTimeout]", "5",
                            "spring.datasource.hikari.data-source-properties[socketTimeout]", "6"))
                    .run();
            if (!Production.enabled(application.getEnvironment()) && !application.getEnvironment().matchesProfiles("(local | test) & !prod")) {
                application.close();
                application = null;
                throw new IllegalStateException("Notification SQS consumer is disabled");
            }
        }
        return application;
    }

    private static IllegalArgumentException invalidEvent() {
        return new IllegalArgumentException("Invalid SQS notification batch");
    }
}

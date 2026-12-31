package com.apexbank.modules.account.infrastructure.scheduling;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.apexbank.shared.scheduling.Production;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Dedicated standard SQS mapping, batch size one. Throw to retain the receipt. */
public final class DemandWakeHandler implements RequestStreamHandler {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final ScheduledJobsHandler jobs = new ScheduledJobsHandler();

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        if (context == null || context.getRemainingTimeInMillis() < DemandWakes.MIN_REMAINING_MILLIS) {
            throw new IllegalStateException("Insufficient time for wake");
        }
        var env = new StandardEnvironment();
        String queue = authorizedQueue(env);
        var id = decode(input, queue);
        var app = jobs.nonWebContext();
        if (!queue.equals(authorizedQueue(app.getEnvironment()))) {
            throw new IllegalStateException("Wake queue mismatch");
        }
        app.getBean(DemandWakes.class).receive(id, context::getRemainingTimeInMillis,
                event -> jobs.handleWake(event, context));
        output.write("{}".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    static String authorizedQueue(Environment env) {
        if (!Production.enabled(env) || !env.getProperty("apexbank.wake.enabled", Boolean.class, false)
                || !env.getProperty("apexbank.wake.consumer-enabled", Boolean.class, false)
                || env.getProperty("apexbank.production.http-enabled", Boolean.class, false)
                || env.getProperty("PRODUCTION_HTTP_ENABLED", Boolean.class, false)) {
            throw new IllegalStateException("Wake consumer inactive");
        }
        return WakeTransport.queueArn(env);
    }

    static UUID decode(InputStream input, String queue) throws IOException {
        byte[] bytes = input.readNBytes(16385);
        if (bytes.length <= 16384) {
            try {
                var records = JSON.readTree(bytes).path("Records");
                var record = records.path(0);
                if (records.isArray() && records.size() == 1 && "aws:sqs".equals(record.path("eventSource").asText())
                        && queue.equals(record.path("eventSourceARN").asText()) && record.path("body").isString()) {
                    String body = record.path("body").asText();
                    UUID id = UUID.fromString(body);
                    if (id.toString().equals(body)) {
                        return id;
                    }
                }
            } catch (tools.jackson.core.JacksonException | IllegalArgumentException invalid) {
                // Do not log a rejected message.
            }
        }
        throw new IllegalArgumentException("Invalid wake receipt");
    }
}

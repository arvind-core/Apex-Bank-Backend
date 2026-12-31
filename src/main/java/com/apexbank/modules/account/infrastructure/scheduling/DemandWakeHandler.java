package com.apexbank.modules.account.infrastructure.scheduling;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.apexbank.shared.scheduling.LambdaPush;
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

/** Dedicated non-web push handler. Function errors leave the event with Lambda's async policy. */
public final class DemandWakeHandler implements RequestStreamHandler {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final ScheduledJobsHandler jobs = new ScheduledJobsHandler();

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        if (context == null || context.getRemainingTimeInMillis() < DemandWakes.MIN_REMAINING_MILLIS
                || context.getRemainingTimeInMillis() > 180_000 || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Insufficient or invalid wake budget");
        }
        authorize(new StandardEnvironment(), context.getInvokedFunctionArn());
        var id = decode(input);
        var app = jobs.nonWebContext();
        authorize(app.getEnvironment(), context.getInvokedFunctionArn());
        app.getBean(DemandWakes.class).receive(id, context::getRemainingTimeInMillis,
                event -> jobs.handleWake(event, context));
        output.write("{}".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    static void authorize(Environment env, String invokedArn) {
        if (!Production.enabled(env) || !DemandWakeConfiguration.flag(env, "enabled")
                || !DemandWakeConfiguration.flag(env, "consumer-enabled")
                || DemandWakeConfiguration.flag(env, "repair-enabled")
                || env.getProperty("apexbank.production.http-enabled", Boolean.class, false)
                || env.getProperty("PRODUCTION_HTTP_ENABLED", Boolean.class, false)
                || !LambdaPush.requireAlias(env.getProperty("apexbank.wake.function-arn", "")).equals(invokedArn)) {
            throw new IllegalStateException("Wake consumer inactive or invoked outside its configured alias");
        }
    }

    static UUID decode(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(129);
        if (bytes.length <= 128) {
            try {
                var event = JSON.readTree(bytes);
                if (event != null && event.isObject() && event.size() == 2
                        && event.path("version").isIntegralNumber() && event.path("version").canConvertToInt()
                        && event.path("version").intValue() == 1 && event.path("revision").isString()) {
                    String revision = event.path("revision").asText();
                    UUID id = UUID.fromString(revision);
                    if (id.toString().equals(revision)) {
                        return id;
                    }
                }
            } catch (tools.jackson.core.JacksonException | IllegalArgumentException invalid) {
                // Do not log a rejected event.
            }
        }
        throw new IllegalArgumentException("Invalid wake event");
    }
}

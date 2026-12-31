package com.apexbank.modules.account.infrastructure.scheduling;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.apexbank.shared.scheduling.Production;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Separate non-web operator invocation. Its identity needs explicit invoke permission. */
public final class WakeRepairHandler implements RequestStreamHandler {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    @Override
    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        requireTime(context);
        authorizeRuntime(new StandardEnvironment());
        var request = decode(input);
        try (var app = ScheduledJobsHandler.nonWebApplication().run("--spring.flyway.enabled=false",
                "--spring.sql.init.mode=never", "--spring.jpa.hibernate.ddl-auto=validate")) {
            requireTime(context);
            var env = app.getEnvironment();
            authorizeRuntime(env);
            var settings = app.getBean(DemandWakeConfiguration.WakeSettings.class);
            if (!settings.repairJobs().contains(request.job()) || request.apply()
                    && !env.getProperty("apexbank.wake.repair-apply-enabled", Boolean.class, false)) {
                throw new IllegalStateException("Wake repair operation not authorized");
            }
            DemandWakes.RepairResult result;
            try {
                result = app.getBean(DemandWakes.class).reconcile(request.job(), request.apply());
            } catch (RuntimeException failure) {
                throw new IllegalStateException("Wake repair incomplete");
            }
            output.write(JSON.writeValueAsBytes(result));
        }
    }

    private static void requireTime(Context context) {
        if (context == null || context.getRemainingTimeInMillis() < 30_000) {
            throw new IllegalStateException("Insufficient time for repair");
        }
    }

    static void authorizeRuntime(Environment env) {
        if (!Production.enabled(env) || !env.getProperty("apexbank.wake.enabled", Boolean.class, false)
                || !env.getProperty("apexbank.wake.repair-enabled", Boolean.class, false)
                || env.getProperty("apexbank.wake.consumer-enabled", Boolean.class, false)
                || env.getProperty("apexbank.production.http-enabled", Boolean.class, false)
                || env.getProperty("PRODUCTION_HTTP_ENABLED", Boolean.class, false)) {
            throw new IllegalStateException("Wake repair inactive");
        }
    }

    static Request decode(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(513);
        if (bytes.length <= 512) {
            try {
                var root = JSON.readTree(bytes);
                var family = root.path("family");
                var apply = root.path("apply");
                boolean hasApply = !apply.isMissingNode();
                if (root.isObject() && family.isString() && root.size() == (hasApply ? 2 : 1)
                        && (!hasApply || apply.isBoolean())) {
                    return new Request(WakeJob.valueOf(family.asText()), hasApply && apply.asBoolean());
                }
            } catch (tools.jackson.core.JacksonException | IllegalArgumentException invalid) {
                // Report the schema violation without echoing any input.
            }
        }
        throw new IllegalArgumentException("Invalid wake repair request");
    }

    record Request(WakeJob job, boolean apply) {}
}

package com.apexbank.modules.notification.infrastructure.queue;

import com.amazonaws.services.lambda.runtime.Context;
import com.amazonaws.services.lambda.runtime.RequestStreamHandler;
import com.apexbank.ApexBankBackendApplication;
import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

abstract class NotificationPushHandler implements RequestStreamHandler {
    private final Channel channel;
    private ConfigurableApplicationContext application;

    NotificationPushHandler(Channel channel) {
        this.channel = channel;
    }

    @Override
    public final void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
        requireTime(context, 45_000);
        authorize(new StandardEnvironment(), channel, context.getInvokedFunctionArn());
        var receipt = DeliveryEnvelope.decode(input.readNBytes(257), channel);
        var app = app();
        authorize(app.getEnvironment(), channel, context.getInvokedFunctionArn());
        requireTime(context, 30_000);
        if (!app.getBean(NotificationDelivery.class).acknowledgeQueued(channel, receipt)) {
            throw new IllegalStateException("Notification sender unavailable");
        }
        output.write("{}".getBytes(StandardCharsets.US_ASCII));
    }

    static void authorize(Environment env, Channel channel, String invokedArn) {
        var target = NotificationPushConfiguration.Targets.load(env).forChannel(channel);
        String family = channel == Channel.EMAIL ? "NOTIFICATION_PUBLICATION" : "TELEGRAM_PUBLICATION";
        if (!target.equals(invokedArn)
                || !channel.name().equals(env.getProperty(NotificationPushConfiguration.PREFIX + "consumer-channel", ""))
                || env.getProperty("apexbank.production.http-enabled", Boolean.class, false)
                || env.getProperty("PRODUCTION_HTTP_ENABLED", Boolean.class, false)
                || env.getProperty("apexbank.wake.consumer-enabled", Boolean.class, false)
                || env.getProperty("apexbank.wake.repair-enabled", Boolean.class, false)
                || !env.getProperty("apexbank.notification.delivery-enabled", Boolean.class,
                        env.getProperty("NOTIFICATION_DELIVERY_ENABLED", Boolean.class, false))
                || !java.util.Arrays.asList(env.getProperty("apexbank.wake.producers", "").split(",", -1)).contains(family)
                || channel == Channel.TELEGRAM && !env.getProperty("apexbank.notification.telegram-delivery-enabled",
                        Boolean.class, env.getProperty("NOTIFICATION_TELEGRAM_DELIVERY_ENABLED", Boolean.class, false))) {
            throw new IllegalStateException("Notification push consumer is inactive or misrouted");
        }
    }

    private static void requireTime(Context context, int minimum) {
        if (context == null || context.getRemainingTimeInMillis() < minimum || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Insufficient notification worker time");
        }
    }

    private synchronized ConfigurableApplicationContext app() {
        if (application == null) {
            application = new SpringApplicationBuilder(ApexBankBackendApplication.class).web(WebApplicationType.NONE)
                    .properties(Map.of("spring.datasource.hikari.data-source-properties[connectTimeout]", "5",
                            "spring.datasource.hikari.data-source-properties[socketTimeout]", "6")).run();
        }
        return application;
    }
}

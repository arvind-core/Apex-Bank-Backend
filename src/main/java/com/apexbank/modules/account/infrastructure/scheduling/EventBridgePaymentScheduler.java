package com.apexbank.modules.account.infrastructure.scheduling;

import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.*;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.UUID;

public final class EventBridgePaymentScheduler {

    private static final DateTimeFormatter SCHEDULE_FORMAT =
            DateTimeFormatter
                    .ofPattern("uuuu-MM-dd'T'HH:mm:ss")
                    .withZone(ZoneOffset.UTC);

    private static final int MAX_EVENT_AGE_SECONDS = 600;
    private static final int MAX_RETRY_ATTEMPTS = 3;

    private final SchedulerClient client;
    private final String groupName;
    private final String lambdaArn;
    private final String schedulerRoleArn;

    public EventBridgePaymentScheduler(
            SchedulerClient client,
            String groupName,
            String lambdaArn,
            String schedulerRoleArn
    ) {
        this.client = Objects.requireNonNull(client);
        this.groupName = requireText(groupName);
        this.lambdaArn = requireText(lambdaArn);
        this.schedulerRoleArn = requireText(schedulerRoleArn);
    }

    public void ensurePresent(
            UUID paymentId,
            Instant scheduledAt
    ) {
        String name = scheduleName(paymentId);
        String expression = scheduleExpression(scheduledAt);
        Target target = target(paymentId);

        var request = CreateScheduleRequest.builder()
                .name(name)
                .groupName(groupName)
                .clientToken(paymentId.toString())
                .scheduleExpression(expression)
                .scheduleExpressionTimezone("UTC")
                .flexibleTimeWindow(window -> window
                        .mode(FlexibleTimeWindowMode.OFF))
                .actionAfterCompletion(ActionAfterCompletion.DELETE)
                .state(ScheduleState.ENABLED)
                .target(target)
                .build();

        try {
            var created = client.createSchedule(request);
            if (created == null || created.scheduleArn() == null || created.scheduleArn().isBlank()) {
                throw new IllegalStateException("Unconfirmed payment schedule");
            }
        } catch (ConflictException conflict) {
            verifyExisting(name, expression, target);
        }
    }

    public void ensureAbsent(UUID paymentId) {
        try {
            client.deleteSchedule(
                    DeleteScheduleRequest.builder()
                            .name(scheduleName(paymentId))
                            .groupName(groupName)
                            .build()
            );
        } catch (ResourceNotFoundException alreadyAbsent) {
            // The desired external state is already satisfied.
        }
    }

    private void verifyExisting(
            String name,
            String expression,
            Target expected
    ) {
        var existing = client.getSchedule(
                GetScheduleRequest.builder()
                        .name(name)
                        .groupName(groupName)
                        .build()
        );

        var actual = existing.target();

        boolean matches =
                name.equals(existing.name())
                && groupName.equals(existing.groupName())
                && expression.equals(existing.scheduleExpression())
                && "UTC".equals(existing.scheduleExpressionTimezone())
                && existing.state() == ScheduleState.ENABLED
                && existing.actionAfterCompletion()
                        == ActionAfterCompletion.DELETE
                && existing.flexibleTimeWindow() != null
                && existing.flexibleTimeWindow().mode()
                        == FlexibleTimeWindowMode.OFF
                && actual != null
                && existing.startDate() == null
                && existing.endDate() == null
                && expected.equals(actual);

        if (!matches) {
            throw new IllegalStateException(
                    "Existing AWS payment schedule configuration differs"
            );
        }
    }

    private Target target(UUID paymentId) {
        String input = """
                {"type":"SCHEDULED_PAYMENT","scheduledPaymentId":"%s"}"""
                .formatted(paymentId);

        return Target.builder()
                .arn(lambdaArn)
                .roleArn(schedulerRoleArn)
                .input(input)
                .retryPolicy(policy -> policy
                        .maximumEventAgeInSeconds(MAX_EVENT_AGE_SECONDS)
                        .maximumRetryAttempts(MAX_RETRY_ATTEMPTS))
                .build();
    }

    public static String scheduleName(UUID paymentId) {
        return "payment-" + Objects.requireNonNull(paymentId);
    }

    static String scheduleExpression(Instant scheduledAt) {
        Objects.requireNonNull(scheduledAt);

        Instant minute =
                scheduledAt.truncatedTo(ChronoUnit.MINUTES);

        if (minute.isBefore(scheduledAt)) {
            minute = minute.plus(1, ChronoUnit.MINUTES);
        }

        return "at(" + SCHEDULE_FORMAT.format(minute) + ")";
    }

    private static String requireText(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "Scheduler configuration is required"
            );
        }

        return value;
    }
}

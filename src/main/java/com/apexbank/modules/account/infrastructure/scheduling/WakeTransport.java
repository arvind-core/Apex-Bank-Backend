package com.apexbank.modules.account.infrastructure.scheduling;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.ActionAfterCompletion;
import software.amazon.awssdk.services.scheduler.model.ConflictException;
import software.amazon.awssdk.services.scheduler.model.CreateScheduleRequest;
import software.amazon.awssdk.services.scheduler.model.FlexibleTimeWindowMode;
import software.amazon.awssdk.services.scheduler.model.ScheduleState;
import software.amazon.awssdk.services.scheduler.model.Target;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

record WakeTransport(SchedulerClient scheduler, SqsClient queue, String arn, String role, String group, String deadLetterArn)
        implements DemandWakes.Transport {
    static String queueArn(Environment env) {
        String value = env.getProperty("apexbank.wake.queue-arn", "");
        if (!value.matches("arn:aws:sqs:[a-z]{2}(?:-[a-z0-9]+)+-[0-9]+:[0-9]{12}:[a-zA-Z0-9_-]{1,80}")
                || value.equals(env.getProperty("apexbank.notification.aws.email-queue-arn", env.getProperty("NOTIFICATION_AWS_EMAIL_QUEUE_ARN", "")))
                || value.equals(env.getProperty("apexbank.notification.aws.telegram-queue-arn", env.getProperty("NOTIFICATION_AWS_TELEGRAM_QUEUE_ARN", "")))) {
            throw new IllegalStateException("A distinct standard wake queue is required");
        }
        return value;
    }

    static void validate(Environment env) {
        String arn = queueArn(env);
        String schedulerDlq = env.getProperty("apexbank.wake.scheduler-dlq-arn", "");
        String redriveDlq = env.getProperty("apexbank.wake.redrive-dlq-arn", "");
        String email = env.getProperty("apexbank.notification.aws.email-queue-arn",
                env.getProperty("NOTIFICATION_AWS_EMAIL_QUEUE_ARN", ""));
        String telegram = env.getProperty("apexbank.notification.aws.telegram-queue-arn",
                env.getProperty("NOTIFICATION_AWS_TELEGRAM_QUEUE_ARN", ""));
        validateTarget(arn, env.getProperty("apexbank.wake.role-arn", ""),
                env.getProperty("apexbank.wake.group", ""), schedulerDlq);
        if (!sameScope(arn, redriveDlq) || redriveDlq.equals(schedulerDlq)
                || schedulerDlq.equals(email) || schedulerDlq.equals(telegram)
                || redriveDlq.equals(email) || redriveDlq.equals(telegram)) {
            throw new IllegalStateException("Invalid wake queue isolation");
        }
    }

    WakeTransport {
        validateTarget(arn, role, group, deadLetterArn);
    }

    private static boolean sameScope(String arn, String target) {
        return !target.equals(arn) && target.matches(arn.substring(0, arn.lastIndexOf(':') + 1) + "[A-Za-z0-9_-]{1,80}");
    }

    private static void validateTarget(String arn, String role, String group, String deadLetterArn) {
        if (!sameScope(arn, deadLetterArn)
                || !role.matches("arn:aws:iam::" + arn.split(":")[4] + ":role/[a-zA-Z0-9_+=,.@/-]+")
                || !group.matches("[0-9A-Za-z_.-]{1,64}")) {
            throw new IllegalStateException("Invalid wake scheduler configuration");
        }
    }

    @Override
    public void register(UUID revision, Instant due, Instant now) {
        String body = revision.toString();
        if (!due.isAfter(now.plusSeconds(120))) {
            // Do not create an at() expression in a minute that could already
            // have begun when the provider processes the request.
            String[] parts = arn.split(":");
            String url = "https://sqs." + parts[3] + ".amazonaws.com/" + parts[4] + "/" + parts[5];
            long delay = due.isAfter(now) ? Duration.between(now, due).plusNanos(999_999_999).toSeconds() : 0;
            var sent = queue.sendMessage(SendMessageRequest.builder().queueUrl(url)
                    .messageBody(body).delaySeconds((int) delay).build());
            if (sent.messageId() == null || sent.messageId().isBlank()) {
                throw new IllegalStateException("Unconfirmed wake");
            }
            return;
        }
        String name = "wake-" + body;
        var target = Target.builder().arn(arn).roleArn(role).input(body)
                .deadLetterConfig(dlq -> dlq.arn(deadLetterArn))
                .retryPolicy(p -> p.maximumRetryAttempts(3).maximumEventAgeInSeconds(600)).build();
        var request = CreateScheduleRequest.builder().name(name).groupName(group).clientToken(body)
                .scheduleExpression(EventBridgePaymentScheduler.scheduleExpression(due))
                .scheduleExpressionTimezone("UTC").flexibleTimeWindow(w -> w.mode(FlexibleTimeWindowMode.OFF))
                .state(ScheduleState.ENABLED).actionAfterCompletion(ActionAfterCompletion.DELETE).target(target).build();
        try {
            var created = scheduler.createSchedule(request);
            if (created.scheduleArn() == null || created.scheduleArn().isBlank()) {
                throw new IllegalStateException("Unconfirmed schedule");
            }
        } catch (ConflictException conflict) {
            var existing = scheduler.getSchedule(r -> r.name(name).groupName(group));
            if (!name.equals(existing.name()) || !group.equals(existing.groupName())
                    || !request.scheduleExpression().equals(existing.scheduleExpression())
                    || !"UTC".equals(existing.scheduleExpressionTimezone()) || !target.equals(existing.target())
                    || !request.flexibleTimeWindow().equals(existing.flexibleTimeWindow())
                    || existing.state() != ScheduleState.ENABLED || existing.startDate() != null || existing.endDate() != null
                    || existing.actionAfterCompletion() != ActionAfterCompletion.DELETE) {
                throw new IllegalStateException("Conflicting wake");
            }
        }
    }
}

package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.LambdaPush;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.scheduler.model.ActionAfterCompletion;
import software.amazon.awssdk.services.scheduler.model.ConflictException;
import software.amazon.awssdk.services.scheduler.model.CreateScheduleRequest;
import software.amazon.awssdk.services.scheduler.model.FlexibleTimeWindowMode;
import software.amazon.awssdk.services.scheduler.model.ScheduleState;
import software.amazon.awssdk.services.scheduler.model.Target;

record WakeTransport(SchedulerClient scheduler, LambdaClient lambda, Destination destination)
        implements DemandWakes.Transport {
    record Destination(String alias, String role, String group, String deadLetterArn) {
        Destination {
            var parts = LambdaPush.requireAlias(alias).split(":");
            if (!role.matches("arn:aws:iam::" + parts[4] + ":role/[a-zA-Z0-9_+=,.@/-]+")
                    || !group.matches("[0-9A-Za-z_.-]{1,64}")
                    || !deadLetterArn.matches("arn:aws:sqs:" + parts[3] + ":" + parts[4] + ":[A-Za-z0-9_-]{1,80}")) {
                throw new IllegalStateException("Invalid wake Scheduler configuration");
            }
        }

        String scheduleArn(String name) {
            var parts = alias.split(":");
            return "arn:aws:scheduler:" + parts[3] + ":" + parts[4] + ":schedule/" + group + "/" + name;
        }

        static Destination load(Environment env) {
            var target = new Destination(env.getProperty("apexbank.wake.function-arn", ""),
                    env.getProperty("apexbank.wake.role-arn", ""),
                    env.getProperty("apexbank.wake.group", ""),
                    env.getProperty("apexbank.wake.scheduler-dlq-arn", ""));
            String unqualified = target.alias.substring(0, target.alias.lastIndexOf(':'));
            for (var other : List.of(
                    env.getProperty("apexbank.scheduling.aws.lambda-arn",
                            env.getProperty("AWS_SCHEDULED_JOBS_LAMBDA_ARN", "")),
                    env.getProperty("apexbank.notification.push.email-function-arn", ""),
                    env.getProperty("apexbank.notification.push.telegram-function-arn", ""))) {
                if (other.equals(unqualified) || other.startsWith(unqualified + ":")) {
                    throw new IllegalStateException("Wake function must be dedicated");
                }
            }
            if (target.group.equals(env.getProperty("apexbank.scheduling.aws.group-name", ""))
                    || target.role.equals(env.getProperty("apexbank.scheduling.aws.execution-role-arn", ""))) {
                throw new IllegalStateException("Wake Scheduler group and role must be dedicated");
            }
            return target;
        }
    }

    @Override
    public void register(UUID revision, Instant due, Instant now) {
        String body = "{\"version\":1,\"revision\":\"" + revision + "\"}";
        if (!due.isAfter(now)) {
            LambdaPush.invoke(lambda, destination.alias(), body);
            return;
        }
        // Leave time to create a schedule whose rounded minute would otherwise
        // start during registration. The stored deadline remains authoritative.
        var registrationFloor = now.plusSeconds(5);
        String name = "wake-" + revision;
        var target = Target.builder().arn(destination.alias()).roleArn(destination.role()).input(body)
                .deadLetterConfig(dlq -> dlq.arn(destination.deadLetterArn()))
                .retryPolicy(p -> p.maximumRetryAttempts(1).maximumEventAgeInSeconds(120)).build();
        var request = CreateScheduleRequest.builder().name(name).groupName(destination.group())
                .clientToken(revision.toString())
                .scheduleExpression(EventBridgePaymentScheduler.scheduleExpression(due.isBefore(registrationFloor)
                        ? registrationFloor : due))
                .scheduleExpressionTimezone("UTC").flexibleTimeWindow(w -> w.mode(FlexibleTimeWindowMode.OFF))
                .state(ScheduleState.ENABLED).actionAfterCompletion(ActionAfterCompletion.DELETE).target(target).build();
        String expectedArn = destination.scheduleArn(name);
        try {
            var created = scheduler.createSchedule(request.toBuilder()
                    .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(2))
                            .apiCallAttemptTimeout(Duration.ofSeconds(1))).build());
            if (!expectedArn.equals(created.scheduleArn())) {
                throw new IllegalStateException("Unconfirmed wake schedule");
            }
        } catch (ConflictException conflict) {
            var existing = scheduler.getSchedule(r -> r.name(name).groupName(destination.group())
                    .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(2))
                            .apiCallAttemptTimeout(Duration.ofSeconds(1))));
            if (!expectedArn.equals(existing.arn()) || !name.equals(existing.name())
                    || !destination.group().equals(existing.groupName())
                    || !request.scheduleExpression().equals(existing.scheduleExpression())
                    || !"UTC".equals(existing.scheduleExpressionTimezone()) || !target.equals(existing.target())
                    || !request.flexibleTimeWindow().equals(existing.flexibleTimeWindow())
                    || existing.state() != ScheduleState.ENABLED || existing.startDate() != null || existing.endDate() != null
                    || existing.actionAfterCompletion() != ActionAfterCompletion.DELETE) {
                throw new IllegalStateException("Conflicting wake schedule");
            }
        }
    }
}

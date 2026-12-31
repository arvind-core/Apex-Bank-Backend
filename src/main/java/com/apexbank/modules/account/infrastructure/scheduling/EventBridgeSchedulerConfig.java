package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.Production;
import org.springframework.context.annotation.Conditional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.scheduler.SchedulerClient;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@Conditional(Production.SchedulerCondition.class)
@ConditionalOnProperty(
        prefix = "apexbank.scheduling.aws",
        name = "enabled",
        havingValue = "true"
)
public class EventBridgeSchedulerConfig {

    @Bean(destroyMethod = "close")
    SchedulerClient schedulerClient(
            @Value("${apexbank.scheduling.aws.region}")
            String region,
            Environment environment
    ) {
        if (environment.matchesProfiles("prod")) {
            throw new IllegalStateException("Live payment scheduling requires a separately approved release");
        }
        validate(region != null && region.matches("[a-z]{2}(?:-[a-z0-9]+)+-[0-9]+"), "region");
        return SchedulerClient.builder()
                .region(Region.of(region))
                .overrideConfiguration(config -> config
                        .apiCallTimeout(Duration.ofSeconds(10))
                        .apiCallAttemptTimeout(Duration.ofSeconds(4)))
                .build();
    }

    @Bean
    EventBridgePaymentScheduler eventBridgePaymentScheduler(
            SchedulerClient client,

            @Value("${apexbank.scheduling.aws.region}")
            String region,

            @Value("${apexbank.scheduling.aws.group-name}")
            String groupName,

            @Value("${apexbank.scheduling.aws.lambda-arn}")
            String lambdaArn,

            @Value("${apexbank.scheduling.aws.execution-role-arn}")
            String executionRoleArn
    ) {
        validate(groupName.matches("[0-9A-Za-z_.-]{1,64}"), "group-name");
        validate(lambdaArn.matches("arn:[a-z0-9-]+:lambda:" + region
                + ":[0-9]{12}:function:[a-zA-Z0-9_-]{1,64}(?::[a-zA-Z0-9_$-]+)?"), "lambda-arn");
        validate(executionRoleArn.matches("arn:[a-z0-9-]+:iam::[0-9]{12}:role/[a-zA-Z0-9_+=,.@/-]+"),
                "execution-role-arn");
        var function = lambdaArn.split(":");
        var role = executionRoleArn.split(":");
        validate(function[1].equals(role[1]) && function[4].equals(role[4]), "execution-role-arn");
        return new EventBridgePaymentScheduler(
                client,
                groupName,
                lambdaArn,
                executionRoleArn
        );
    }

    private static void validate(boolean valid, String property) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid Scheduler configuration property: " + property);
        }
    }
}

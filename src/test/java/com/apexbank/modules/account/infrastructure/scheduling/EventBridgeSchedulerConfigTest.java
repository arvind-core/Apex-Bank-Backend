package com.apexbank.modules.account.infrastructure.scheduling;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.scheduler.SchedulerClient;

import static org.assertj.core.api.Assertions.assertThat;

class EventBridgeSchedulerConfigTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(EventBridgeSchedulerConfig.class);
    private final ApplicationContextRunner enabled = runner.withPropertyValues(
            "apexbank.scheduling.aws.enabled=true",
            "apexbank.scheduling.aws.region=ap-south-1",
            "apexbank.scheduling.aws.group-name=apexbank-dev-scheduled-payments",
            "apexbank.scheduling.aws.lambda-arn=arn:aws:lambda:ap-south-1:111122223333:function:scheduled-jobs",
            "apexbank.scheduling.aws.execution-role-arn=arn:aws:iam::111122223333:role/scheduler");

    @Test
    void isDisabledByDefault() {
        runner.run(context -> assertThat(context).doesNotHaveBean(SchedulerClient.class)
                .doesNotHaveBean(EventBridgePaymentScheduler.class));
    }

    @Test
    void buildsAClientWithoutCallingAws() {
        enabled.run(context -> {
            assertThat(context).hasSingleBean(SchedulerClient.class).hasSingleBean(EventBridgePaymentScheduler.class);
            var configuration = context.getBean(SchedulerClient.class).serviceClientConfiguration().overrideConfiguration();
            assertThat(configuration.apiCallTimeout()).contains(java.time.Duration.ofSeconds(10));
            assertThat(configuration.apiCallAttemptTimeout()).contains(java.time.Duration.ofSeconds(4));
        });
    }

    @Test
    void rejectsMissingOrInconsistentConfiguration() {
        enabled.withPropertyValues("apexbank.scheduling.aws.group-name=")
                .run(context -> assertThat(context).hasFailed());
        enabled.withPropertyValues("apexbank.scheduling.aws.region=us-east-1")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void productionSchedulerRequiresUnmixedExplicitOptIn() {
        var prod = enabled.withPropertyValues("spring.profiles.active=prod");
        prod.run(context -> assertThat(context).doesNotHaveBean(SchedulerClient.class));
        prod.withPropertyValues("apexbank.production.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(SchedulerClient.class));
        enabled.withPropertyValues("spring.profiles.active=prod,local", "apexbank.production.enabled=true")
                .run(context -> assertThat(context).doesNotHaveBean(SchedulerClient.class));
    }
}

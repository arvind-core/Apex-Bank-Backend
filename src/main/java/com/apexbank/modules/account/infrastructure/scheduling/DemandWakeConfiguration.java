package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.Production;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.sqs.SqsClient;

@Configuration(proxyBeanMethods = false)
@Profile("prod & !local & !test")
@Conditional(Production.SchedulerCondition.class)
@ConditionalOnProperty(name = "apexbank.wake.enabled", havingValue = "true")
class DemandWakeConfiguration {
    private static final ClientOverrideConfiguration TIMEOUTS = ClientOverrideConfiguration.builder()
            .apiCallTimeout(Duration.ofSeconds(2)).apiCallAttemptTimeout(Duration.ofSeconds(1)).build();

    @Bean(defaultCandidate = false, destroyMethod = "close")
    SchedulerClient wakeScheduler(Environment env) {
        return SchedulerClient.builder().region(Region.of(WakeTransport.queueArn(env).split(":")[3]))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).overrideConfiguration(TIMEOUTS).build();
    }

    @Bean(destroyMethod = "close")
    SqsClient wakeQueue(Environment env) {
        return SqsClient.builder().region(Region.of(WakeTransport.queueArn(env).split(":")[3]))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).overrideConfiguration(TIMEOUTS).build();
    }

    @Bean
    DemandWakes demandWakes(Environment env, JdbcClient jdbc, JpaTransactionManager manager, EntityManager entities,
                            Clock clock, @Qualifier("wakeScheduler") SchedulerClient scheduler, SqsClient queue) {
        var transport = new WakeTransport(scheduler, queue, WakeTransport.queueArn(env),
                env.getRequiredProperty("apexbank.wake.role-arn"), env.getRequiredProperty("apexbank.wake.group"),
                env.getRequiredProperty("apexbank.wake.scheduler-dlq-arn"));
        var jobs = Arrays.stream(env.getRequiredProperty("apexbank.wake.producers").split(",", -1))
                .map(String::strip).map(WakeJob::valueOf).collect(Collectors.toUnmodifiableSet());
        var tx = new TransactionTemplate(manager);
        tx.setTimeout(8);
        var wakes = new DemandWakes(jdbc, tx, clock, env, transport, entities::flush, jobs);
        manager.addListener(wakes.listener);
        return wakes;
    }
}

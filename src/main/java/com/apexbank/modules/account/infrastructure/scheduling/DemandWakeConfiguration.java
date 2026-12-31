package com.apexbank.modules.account.infrastructure.scheduling;

import com.apexbank.shared.scheduling.Production;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Lazy;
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
@Profile("prod")
class DemandWakeConfiguration {
    private static final ClientOverrideConfiguration TIMEOUTS = ClientOverrideConfiguration.builder()
            .apiCallTimeout(Duration.ofSeconds(2)).apiCallAttemptTimeout(Duration.ofSeconds(1)).build();

    @Bean
    WakeSettings wakeSettings(Environment env) {
        return WakeSettings.load(env);
    }

    @Lazy
    @ConditionalOnProperty(name = "apexbank.wake.enabled", havingValue = "true")
    @Bean(defaultCandidate = false, destroyMethod = "close")
    SchedulerClient wakeScheduler(Environment env) {
        return SchedulerClient.builder().region(Region.of(WakeTransport.queueArn(env).split(":")[3]))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).overrideConfiguration(TIMEOUTS).build();
    }

    @Lazy
    @ConditionalOnProperty(name = "apexbank.wake.enabled", havingValue = "true")
    @Bean(destroyMethod = "close")
    SqsClient wakeQueue(Environment env) {
        return SqsClient.builder().region(Region.of(WakeTransport.queueArn(env).split(":")[3]))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).overrideConfiguration(TIMEOUTS).build();
    }

    @Bean
    @ConditionalOnProperty(name = "apexbank.wake.enabled", havingValue = "true")
    DemandWakes.Transport wakeTransport(Environment env, @Qualifier("wakeScheduler") SchedulerClient scheduler, SqsClient queue) {
        return new WakeTransport(scheduler, queue, WakeTransport.queueArn(env),
                env.getRequiredProperty("apexbank.wake.role-arn"), env.getRequiredProperty("apexbank.wake.group"),
                env.getRequiredProperty("apexbank.wake.scheduler-dlq-arn"));
    }

    @Bean
    @ConditionalOnProperty(name = "apexbank.wake.enabled", havingValue = "true")
    DemandWakes demandWakes(Environment env, JdbcClient jdbc, JpaTransactionManager manager, EntityManager entities,
                            Clock clock, DemandWakes.Transport transport, WakeSettings settings) {
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(8);
        var wakes = new DemandWakes(jdbc, tx, clock, env, transport, entities::flush, settings.producers(), settings.jobs());
        manager.addListener(wakes.listener);
        return wakes;
    }

    record WakeSettings(Set<WakeJob> producers, Set<WakeJob> jobs, Set<WakeJob> repairJobs) {
        static WakeSettings load(Environment env) {
            boolean enabled = flag(env, "enabled");
            boolean consumer = flag(env, "consumer-enabled");
            boolean repair = flag(env, "repair-enabled");
            boolean apply = flag(env, "repair-apply-enabled");
            if (!enabled && !consumer && !repair && !apply) {
                return new WakeSettings(Set.of(), Set.of(), Set.of());
            }
            if (!enabled || !Production.enabled(env) || apply && !repair
                    || (consumer || repair) && (consumer && repair
                        || env.getProperty("apexbank.production.http-enabled", Boolean.class, false)
                        || env.getProperty("PRODUCTION_HTTP_ENABLED", Boolean.class, false))) {
                throw new IllegalStateException("Inconsistent wake activation");
            }
            WakeTransport.validate(env);
            var jobs = parse(env, "jobs");
            var producers = parse(env, "producers");
            var repairJobs = parse(env, "repair-jobs");
            if (jobs.isEmpty() || (!consumer && !repair && producers.isEmpty()) || !jobs.containsAll(producers) || !jobs.containsAll(repairJobs)
                    || repair != !repairJobs.isEmpty()
                    || !jobs.containsAll(requiredCrossFamilyProducers(jobs, env))
                    || consumer && !producers.containsAll(requiredCrossFamilyProducers(jobs, env))
                    || !producers.containsAll(requiredCrossFamilyProducers(producers, env))) {
                throw new IllegalStateException("Inconsistent wake family selection");
            }
            for (var job : jobs) {
                if (!job.dependenciesEnabled(env) || consumer && !Production.job(env, job.name())) {
                    throw new IllegalStateException("Unavailable wake family: " + job.name());
                }
            }
            return new WakeSettings(producers, jobs, repairJobs);
        }

        private static Set<WakeJob> requiredCrossFamilyProducers(Set<WakeJob> sources, Environment env) {
            var targets = EnumSet.noneOf(WakeJob.class);
            if (sources.contains(WakeJob.STATEMENT_GENERATION)) {
                targets.add(WakeJob.STATEMENT_MAINTENANCE);
            }
            if (sources.contains(WakeJob.NOTIFICATION_RECONCILIATION)) {
                targets.add(WakeJob.NOTIFICATION_PUBLICATION);
                if (env.getProperty("apexbank.notification.telegram-delivery-enabled", Boolean.class, false)) {
                    targets.add(WakeJob.TELEGRAM_PUBLICATION);
                }
                if (env.getProperty("apexbank.notification.cleanup-enabled", Boolean.class, false)) {
                    targets.add(WakeJob.NOTIFICATION_CLEANUP);
                }
            }
            return targets;
        }

        private static Set<WakeJob> parse(Environment env, String key) {
            String raw = env.getProperty("apexbank.wake." + key, "");
            var result = EnumSet.noneOf(WakeJob.class);
            if (!raw.isEmpty()) {
                for (var value : raw.split(",", -1)) {
                    try {
                        if (!result.add(WakeJob.valueOf(value))) {
                            throw new IllegalArgumentException();
                        }
                    } catch (IllegalArgumentException invalid) {
                        throw new IllegalStateException("Invalid wake family list: " + key);
                    }
                }
            }
            return Set.copyOf(result);
        }
    }

    static boolean flag(Environment env, String name) {
        String value = env.getProperty("apexbank.wake." + name, "false");
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new IllegalStateException("Invalid wake activation flag");
        }
        return Boolean.parseBoolean(value);
    }
}

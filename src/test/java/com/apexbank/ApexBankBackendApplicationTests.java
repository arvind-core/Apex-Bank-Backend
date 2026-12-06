package com.apexbank;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;

import java.time.Clock;
import java.time.ZoneOffset;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
public class ApexBankBackendApplicationTests {

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private Environment environment;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void contextProvidesUtcClockBean(){
        Clock clock = applicationContext.getBean(Clock.class);
        assertThat(clock).isNotNull();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
    }

    @Test
    void coreFoundationPropertiesAreConfigured(){
        assertThat(environment.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
        assertThat(environment.getProperty("spring.jpa.open-in-view")).isEqualTo("false");
        assertThat(environment.getProperty("server.forward-headers-strategy")).isEqualTo("none");
        assertThat(environment.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health,info,metrics");
        assertThat(environment.getProperty("apexbank.business-time-zone")).isEqualTo("Asia/Kolkata");
        assertThat(environment.getProperty("apexbank.default-currency")).isEqualTo("INR");
    }

    @Test
    void databaseIsPostgreSqlAndFlywayBaselineIsApplied(){
        String version = jdbcClient.sql("SELECT version()").query(String.class).single();
        assertThat(version).containsIgnoringCase("PostgreSQL");

        Integer appliedMigrations = jdbcClient
                .sql("SELECT COUNT(*) FROM flyway_schema_history WHERE success = true")
                .query(Integer.class)
                .single();
        assertThat(appliedMigrations).isGreaterThanOrEqualTo(1);
    }

    @Test
    void contextProvidesStringRedisTemplateBean() {
        StringRedisTemplate redisTemplate =
                applicationContext.getBean(StringRedisTemplate.class);

        RedisConnectionFactory connectionFactory =
                applicationContext.getBean(RedisConnectionFactory.class);

        assertThat(redisTemplate.getConnectionFactory())
                .isSameAs(connectionFactory);

        assertThat(connectionFactory)
                .isInstanceOf(LettuceConnectionFactory.class);
    }

    @Test
    void redisInfrastructurePropertiesAreConfigured() {
        assertThat(environment.getProperty("spring.data.redis.connect-timeout"))
                .isEqualTo("2s");

        assertThat(environment.getProperty("spring.data.redis.timeout"))
                .isEqualTo("2s");

        assertThat(environment.getProperty("spring.data.redis.repositories.enabled"))
                .isEqualTo("false");

        assertThat(environment.getProperty("spring.data.redis.lettuce.pool.enabled"))
                .isEqualTo("false");

        assertThat(environment.getProperty("management.health.redis.enabled"))
                .isEqualTo("false");
    }

    @Test
    void contextProvidesJavaMailSenderBean() {
        assertThat(applicationContext.getBeansOfType(
                JavaMailSender.class
        )).hasSize(1);
    }

    @Test
    void sharedForwardedHeaderConfigurationIsPreserved()
            throws IOException {

        var propertySources = new YamlPropertySourceLoader()
                .load(
                        "shared-application",
                        new ClassPathResource("application.yml")
                );

        assertThat(propertySources)
                .singleElement()
                .satisfies(source ->
                        assertThat(source.getProperty(
                                "server.forward-headers-strategy"
                        )).isEqualTo("framework")
                );
    }
}

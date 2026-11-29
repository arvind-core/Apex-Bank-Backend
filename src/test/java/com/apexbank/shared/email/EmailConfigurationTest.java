package com.apexbank.shared.email;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class EmailConfigurationTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            MailSenderAutoConfiguration.class,
                            ValidationAutoConfiguration.class
                    ))
                    .withUserConfiguration(EmailConfig.class)
                    .withPropertyValues(
                            "spring.mail.host=127.0.0.1",
                            "spring.mail.port=1025",
                            "spring.mail.protocol=smtp",
                            "apexbank.email.from=no-reply@apexbank.example",
                            "spring.mail.properties[mail.smtp.connectiontimeout]=3000",
                            "spring.mail.properties[mail.smtp.timeout]=3000",
                            "spring.mail.properties[mail.smtp.writetimeout]=3000"
                    );

    private final ApplicationContextRunner productionContextRunner =
            contextRunner
                    .withInitializer(context ->
                            context.getEnvironment()
                                    .setActiveProfiles("prod"))
                    .withPropertyValues(
                            "spring.mail.port=587",
                            "spring.mail.username=test-smtp-user",
                            "spring.mail.password=test-smtp-password",
                            "spring.mail.properties[mail.smtp.auth]=true",
                            "spring.mail.properties[mail.smtp.starttls.enable]=true",
                            "spring.mail.properties[mail.smtp.starttls.required]=true",
                            "spring.mail.properties[mail.smtp.ssl.checkserveridentity]=true",
                            "spring.mail.properties[mail.debug]=false"
                    );

    @Test
    void registersEmailAdapterAndBindsSenderConfiguration() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(JavaMailSender.class);
            assertThat(context).hasSingleBean(EmailSender.class);
            assertThat(context).hasSingleBean(EmailProperties.class);

            assertThat(context.getBean(EmailSender.class))
                    .isInstanceOf(SmtpEmailSender.class);

            assertThat(context.getBean(EmailProperties.class).from())
                    .isEqualTo("no-reply@apexbank.example");
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "   ",
            "invalid-email",
            "Apex Bank <sender@example.com>",
            "sender@example.com, other@example.com",
            "sender@example.com\r\nBcc: other@example.com"
    })
    void rejectsInvalidConfiguredSender(String sender) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new EmailProperties(sender))
                .withMessage("Invalid email sender.");
    }

    @Test
    void acceptsSecureProductionConfigurationWithoutConnecting() {
        productionContextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(EmailSender.class);

            JavaMailSenderImpl sender =
                    context.getBean(JavaMailSenderImpl.class);

            assertThat(sender.getPort()).isEqualTo(587);

            assertThat(sender.getJavaMailProperties())
                    .containsEntry("mail.smtp.auth", "true")
                    .containsEntry("mail.smtp.starttls.enable", "true")
                    .containsEntry("mail.smtp.starttls.required", "true")
                    .containsEntry(
                            "mail.smtp.ssl.checkserveridentity",
                            "true"
                    );
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "spring.mail.host=",
            "spring.mail.username=",
            "spring.mail.password=",
            "spring.mail.port=0",
            "spring.mail.protocol=smtps",
            "spring.mail.properties[mail.smtp.auth]=false",
            "spring.mail.properties[mail.smtp.starttls.enable]=false",
            "spring.mail.properties[mail.smtp.starttls.required]=false",
            "spring.mail.properties[mail.smtp.ssl.checkserveridentity]=false",
            "spring.mail.properties[mail.smtp.ssl.trust]=*",
            "spring.mail.properties[mail.debug]=true",
            "spring.mail.properties[mail.smtp.connectiontimeout]=0",
            "spring.mail.properties[mail.smtp.timeout]=0",
            "spring.mail.properties[mail.smtp.writetimeout]=0",
            "spring.mail.properties[mail.debug.auth]=true",
            "spring.mail.properties[mail.smtp.socketFactory]=example.UnsafeFactory",
            "spring.mail.properties[mail.smtp.socketFactory.class]=example.UnsafeFactory",
            "spring.mail.properties[mail.smtp.ssl.socketFactory]=example.UnsafeFactory",
            "spring.mail.properties[mail.smtp.ssl.socketFactory.class]=example.UnsafeFactory"
    })
    void rejectsUnsafeProductionConfiguration(String property) {
        productionContextRunner
                .withPropertyValues(property)
                .run(context -> {
                    assertThat(context).hasFailed();

                    assertThat(context.getStartupFailure())
                            .hasRootCauseMessage(
                                    "Unsafe production SMTP configuration."
                            );
                });
    }

    @Test
    void commonConfigurationDefinesTimeoutsAndFailureIsolation()
            throws IOException {

        PropertySource<?> properties = loadYaml(
                new ClassPathResource("application.yml")
        );

        assertProperty(properties,
                "spring.mail.protocol", "smtp");

        assertProperty(properties,
                "spring.mail.test-connection", "false");

        assertProperty(properties,
                "management.health.mail.enabled", "false");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.connectiontimeout]",
                "3000");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.timeout]",
                "3000");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.writetimeout]",
                "3000");

        assertProperty(properties,
                "spring.mail.properties[mail.debug]", "false");

        assertProperty(properties,
                "spring.mail.properties[mail.debug.auth]", "false");

        assertProperty(properties,
                "logging.level.org.eclipse.angus.mail", "OFF");

        assertProperty(properties,
                "logging.level.jakarta.mail", "OFF");
    }

    @Test
    void productionConfigurationExternalizesCredentialsAndRequiresTls()
            throws IOException {

        PropertySource<?> properties = loadYaml(
                new ClassPathResource("application-prod.yml")
        );

        assertProperty(properties,
                "spring.mail.host", "${SMTP_HOST:}");

        assertProperty(properties,
                "spring.mail.port", "${SMTP_PORT:587}");

        assertProperty(properties,
                "spring.mail.username", "${SMTP_USERNAME:}");

        assertProperty(properties,
                "spring.mail.password", "${SMTP_PASSWORD:}");

        assertProperty(properties,
                "apexbank.email.from", "${SMTP_FROM:}");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.auth]", "true");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.starttls.enable]",
                "true");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.starttls.required]",
                "true");

        assertProperty(properties,
                "spring.mail.properties[mail.smtp.ssl.checkserveridentity]",
                "true");

        assertThat(properties.getProperty(
                "spring.mail.properties[mail.smtp.ssl.trust]"
        )).isNull();
    }

    @Test
    void localAndTestConfigurationsUseLoopbackSmtp()
            throws IOException {

        PropertySource<?> local = loadYaml(
                new FileSystemResource(
                        "src/main/resources/application-local.yml.example"
                )
        );

        PropertySource<?> test = loadYaml(
                new ClassPathResource("application-test.yml")
        );

        for (PropertySource<?> properties :
                new PropertySource<?>[]{local, test}) {

            assertProperty(properties,
                    "spring.mail.host", "127.0.0.1");

            assertProperty(properties,
                    "spring.mail.port", "1025");

            assertProperty(properties,
                    "spring.mail.properties[mail.smtp.auth]",
                    "false");

            assertProperty(properties,
                    "spring.mail.properties[mail.smtp.starttls.enable]",
                    "false");

            assertProperty(properties,
                    "spring.mail.properties[mail.smtp.starttls.required]",
                    "false");

            assertProperty(properties,
                    "apexbank.email.from",
                    "no-reply@apexbank.example");
        }
    }

    private static PropertySource<?> loadYaml(Resource resource)
            throws IOException {

        return new YamlPropertySourceLoader()
                .load("configuration", resource)
                .getFirst();
    }

    private static void assertProperty(
            PropertySource<?> properties,
            String key,
            String expected
    ) {
        assertThat(properties.getProperty(key))
                .as("Required configuration property: %s", key)
                .isNotNull();

        assertThat(String.valueOf(properties.getProperty(key)))
                .as("Configuration value for: %s", key)
                .isEqualTo(expected);
    }
}
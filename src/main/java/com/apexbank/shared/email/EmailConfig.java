package com.apexbank.shared.email;

import com.apexbank.shared.scheduling.Production;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.util.StringUtils;

import java.util.Properties;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EmailProperties.class)
class EmailConfig {

    @Bean
    EmailSender emailSender(
            JavaMailSender javaMailSender,
            EmailProperties emailProperties,
            Environment environment
    ) {
        if (environment.matchesProfiles("prod")) {
            validateProductionConfiguration(javaMailSender, Production.enabled(environment) ? 3000 : 10000);
        }

        return new SmtpEmailSender(
                javaMailSender, emailProperties
        );
    }

    @Bean
    AttachmentEmailSender attachmentEmailSender(JavaMailSender sender, EmailProperties properties, Environment environment) {
        if (Production.enabled(environment)
                && environment.getProperty("apexbank.statement.delivery-enabled", boolean.class, false)) {
            validateProductionConfiguration(sender, 3000);
            return new SmtpAttachmentEmailSender(sender, properties.from(), false, true);
        }
        return new SmtpAttachmentEmailSender(sender, properties.from(),
                environment.matchesProfiles("local & !prod", "test & !prod"));
    }

    static void validateProductionConfiguration(
            JavaMailSender javaMailSender, int maximumMillis
    ) {
        if (!(javaMailSender instanceof JavaMailSenderImpl sender)) {
            throw unsafeConfiguration();
        }

        Properties properties = sender.getJavaMailProperties();

        if (!StringUtils.hasText(sender.getHost())
                || !sender.getHost().matches("(?=.{1,253}$)[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:[.][A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*")
                || !SmtpAttachmentEmailSender.ALLOWED_PROPERTIES.containsAll(properties.keySet())
                || !SmtpAttachmentEmailSender.ALLOWED_PROPERTIES.containsAll(properties.stringPropertyNames())
                || !StringUtils.hasText(sender.getUsername())
                || !StringUtils.hasText(sender.getPassword())
                || sender.getPort() < 1
                || sender.getPort() > 65535
                || !"smtp".equals(sender.getProtocol())
                || !isEnabled(properties, "mail.smtp.auth")
                || !isEnabled(properties, "mail.smtp.starttls.enable")
                || !isEnabled(properties, "mail.smtp.starttls.required")
                || !isEnabled(properties, "mail.smtp.ssl.checkserveridentity")
                || properties.containsKey("mail.smtp.ssl.trust")
                || properties.containsKey("mail.smtp.socketFactory")
                || properties.containsKey("mail.smtp.socketFactory.class")
                || properties.containsKey("mail.smtp.ssl.socketFactory")
                || properties.containsKey("mail.smtp.ssl.socketFactory.class")
                || isEnabled(properties, "mail.debug")
                || isEnabled(properties, "mail.debug.auth")
                || !boundedTimeout(properties, maximumMillis, "mail.smtp.connectiontimeout")
                || !boundedTimeout(properties, maximumMillis, "mail.smtp.timeout")
                || !boundedTimeout(properties, maximumMillis, "mail.smtp.writetimeout")) {

            throw unsafeConfiguration();
        }
    }

    private static boolean isEnabled(
            Properties properties,
            String key
    ) {
        return Boolean.parseBoolean(
                properties.getProperty(key)
        );
    }

    private static boolean boundedTimeout(
            Properties properties, int maximumMillis,
            String key
    ) {
        try {
            int millis = Integer.parseInt(properties.getProperty(key));
            return millis > 0 && millis <= maximumMillis;

        } catch (NumberFormatException exception) {
            return false;
        }
    }

    private static IllegalStateException unsafeConfiguration() {
        return new IllegalStateException(
                "Unsafe production SMTP configuration."
        );
    }
}
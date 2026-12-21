package com.apexbank.shared.email;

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
            validateProductionConfiguration(javaMailSender);
        }

        return new SmtpEmailSender(
                javaMailSender, emailProperties
        );
    }

    @Bean
    AttachmentEmailSender attachmentEmailSender(JavaMailSender sender, EmailProperties properties, Environment environment) {
        return new SmtpAttachmentEmailSender(sender, properties.from(),
                environment.matchesProfiles("local & !prod", "test & !prod"));
    }

    private static void validateProductionConfiguration(
            JavaMailSender javaMailSender
    ) {
        if (!(javaMailSender instanceof JavaMailSenderImpl sender)) {
            throw unsafeConfiguration();
        }

        Properties properties = sender.getJavaMailProperties();

        if (!StringUtils.hasText(sender.getHost())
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
                || !hasPositiveTimeout(properties, "mail.smtp.connectiontimeout")
                || !hasPositiveTimeout(properties, "mail.smtp.timeout")
                || !hasPositiveTimeout(properties, "mail.smtp.writetimeout")) {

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

    private static boolean hasPositiveTimeout(
            Properties properties,
            String key
    ) {
        try {
            return Integer.parseInt(
                    properties.getProperty(key)
            ) > 0;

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
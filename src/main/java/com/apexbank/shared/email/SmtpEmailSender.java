package com.apexbank.shared.email;

import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

class SmtpEmailSender implements EmailSender {

    private final JavaMailSender javaMailSender;
    private final EmailProperties emailProperties;

    SmtpEmailSender(
            JavaMailSender javaMailSender,
            EmailProperties emailProperties
    ) {
        this.javaMailSender = javaMailSender;
        this.emailProperties = emailProperties;
    }

    @Override
    public void send(String recipient, String subject, String body) {
        validateRecipient(recipient);
        validateSubject(subject);
        validateBody(body);

        SimpleMailMessage message = new SimpleMailMessage();

        message.setFrom(emailProperties.from());
        message.setTo(recipient);
        message.setSubject(subject);
        message.setText(body);

        try {
            javaMailSender.send(message);
        } catch (MailException exception) {
            throw new EmailDeliveryException();
        }
    }

    private static void validateRecipient(String recipient) {
        if (!EmailAddressValidator.isValid(recipient)) {
            throw new IllegalArgumentException(
                    "Invalid email recipient."
            );
        }
    }

    private static void validateSubject(String subject) {
        if (subject == null
                || subject.isBlank()
                || EmailAddressValidator
                .containsControlCharacters(subject)) {
            throw new IllegalArgumentException(
                    "Invalid email subject."
            );
        }
    }

    private static void validateBody(String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid email body."
            );
        }
    }
}
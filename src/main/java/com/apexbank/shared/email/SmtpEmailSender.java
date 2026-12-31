package com.apexbank.shared.email;

import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

@Slf4j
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

        long started = System.nanoTime();
        try {
            javaMailSender.send(message);
            log.atInfo()
                    .addKeyValue("event", "SMTP_SUBMISSION_SUCCEEDED")
                    .addKeyValue("operation", "SMTP_SUBMISSION")
                    .addKeyValue("outcome", "SUCCEEDED")
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("SMTP accepted submission");
        } catch (MailException exception) {
            log.atError()
                    .addKeyValue("event", "SMTP_SUBMISSION_FAILED")
                    .addKeyValue("operation", "SMTP_SUBMISSION")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "EMAIL_DELIVERY_FAILED")
                    .addKeyValue("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
                    .log("SMTP submission failed");
            throw new EmailDeliveryException(switch (SmtpAttachmentEmailSender.classifySubmissionFailure(exception)) {
                case RETRYABLE_REJECTION -> EmailDeliveryException.Acceptance.RETRYABLE_REFUSAL;
                case REJECTED -> EmailDeliveryException.Acceptance.REFUSED;
                default -> EmailDeliveryException.Acceptance.UNKNOWN;
            });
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

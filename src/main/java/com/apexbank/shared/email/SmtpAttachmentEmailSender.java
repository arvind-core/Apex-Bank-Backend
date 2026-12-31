package com.apexbank.shared.email;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.util.Properties;
import java.util.Set;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.util.MailConnectException;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

final class SmtpAttachmentEmailSender implements AttachmentEmailSender {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    static final Set<String> ALLOWED_PROPERTIES = Set.of("mail.smtp.connectiontimeout", "mail.smtp.timeout",
            "mail.smtp.writetimeout", "mail.smtp.auth", "mail.smtp.starttls.enable", "mail.smtp.starttls.required",
            "mail.smtp.ssl.checkserveridentity", "mail.debug", "mail.debug.auth");

    private final JavaMailSender sender;
    private final String from;
    private final boolean local;
    private final boolean production;

    SmtpAttachmentEmailSender(JavaMailSender sender, String from, boolean local) {
        this(sender, from, local, false);
    }

    SmtpAttachmentEmailSender(JavaMailSender sender, String from, boolean local, boolean production) {
        this.production = production;
        this.sender = sender;
        this.from = from;
        this.local = local;
    }

    @Override
    public boolean available() {
        if (production) {
            EmailConfig.validateProductionConfiguration(sender, 3000);
            return true;
        }
        if (!local || !(sender instanceof JavaMailSenderImpl smtp)
                || !("127.0.0.1".equals(smtp.getHost()) || "::1".equals(smtp.getHost()))
                || !"smtp".equals(smtp.getProtocol()) || smtp.getPort() < 1 || smtp.getPort() > 65535
                || smtp.getUsername() != null && !smtp.getUsername().isBlank()) {
            return false;
        }
        Properties properties = smtp.getJavaMailProperties();
        return !properties.containsKey("mail.smtp.ssl.checkserveridentity")
                && ALLOWED_PROPERTIES.containsAll(properties.stringPropertyNames())
                && properties.stringPropertyNames().stream().allMatch(key ->
                    key.endsWith("timeout") || "false".equalsIgnoreCase(properties.getProperty(key)))
                && boundedTimeout(properties, "mail.smtp.connectiontimeout")
                && boundedTimeout(properties, "mail.smtp.timeout")
                && boundedTimeout(properties, "mail.smtp.writetimeout");
    }

    @Override
    public Outcome send(String recipient, String filename, String mediaType, byte[] attachment) {
        if (!available()) {
            return Outcome.RETRYABLE_REJECTION;
        }
        MimeMessage message;
        try {
            message = prepare(recipient, filename, mediaType, attachment);
        } catch (MessagingException | IllegalArgumentException | MailException invalid) {
            return Outcome.REJECTED;
        }
        try {
            sender.send(message);
            return Outcome.ACCEPTED;
        } catch (MailException failure) {
            return classifySubmissionFailure(failure);
        }
    }

    MimeMessage prepare(String recipient, String filename, String mediaType, byte[] attachment) throws MessagingException {
        boolean supported = ("application/pdf".equals(mediaType) && "apex-bank-statement.pdf".equals(filename))
                || ("text/csv".equals(mediaType) && "apex-bank-statement.csv".equals(filename));
        if (!EmailAddressValidator.isValid(recipient) || !supported || attachment.length < 1 || attachment.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid document attachment.");
        }
        var message = sender.createMimeMessage();
        var helper = new MimeMessageHelper(message, true, "UTF-8");
        helper.setFrom(from);
        helper.setTo(recipient);
        helper.setSubject("Your Apex Bank account statement");
        helper.setText("Your requested Apex Bank account statement is attached.");
        helper.addAttachment(filename, new ByteArrayResource(attachment), mediaType);
        return message;
    }

    static Outcome classifySubmissionFailure(MailException failure) {
        if (failure instanceof MailAuthenticationException) {
            return Outcome.REJECTED;
        }
        if (failure instanceof MailSendException send) {
            var failures = send.getMessageExceptions();
            return failures.length == 1 ? classify(failures[0]) : classify(send.getCause());
        }
        return Outcome.AMBIGUOUS;
    }

    private static Outcome classify(Throwable failure) {
        if (failure instanceof MailConnectException) {
            return Outcome.RETRYABLE_REJECTION;
        }
        if (failure instanceof SMTPSendFailedException smtp && noneSent(smtp.getValidSentAddresses())) {
            return rejection(smtp.getReturnCode());
        }
        if (failure instanceof SMTPAddressFailedException smtp && noneSent(smtp.getValidSentAddresses())) {
            return rejection(smtp.getReturnCode());
        }
        return Outcome.AMBIGUOUS;
    }

    private static boolean noneSent(Address[] addresses) {
        return addresses == null || addresses.length == 0;
    }

    private static Outcome rejection(int code) {
        if (code >= 400 && code < 500) {
            return Outcome.RETRYABLE_REJECTION;
        }
        return code >= 500 && code < 600 ? Outcome.REJECTED : Outcome.AMBIGUOUS;
    }

    private static boolean boundedTimeout(Properties values, String key) {
        try {
            int millis = Integer.parseInt(values.getProperty(key));
            return millis > 0 && millis <= 3000;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }
}

package com.apexbank.shared.email;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class SmtpEmailLoggingTest {

    @Test
    void recordsSubmissionOutcomeWithoutProviderOrMessageData() {
        var logger = (Logger) LoggerFactory.getLogger(SmtpEmailSender.class);
        Level previous = logger.getLevel();
        var capture = new ListAppender<ILoggingEvent>();
        capture.setContext(logger.getLoggerContext());
        capture.start();
        logger.addAppender(capture);
        logger.setLevel(Level.INFO);
        try {
            JavaMailSender mail = mock(JavaMailSender.class);
            var sender = new SmtpEmailSender(mail, new EmailProperties("sender@example.com"));
            sender.send("recipient@example.com", "private-subject", "private-otp-123456");
            doThrow(new MailSendException("private-provider-password"))
                    .when(mail).send(any(SimpleMailMessage.class));
            assertThatThrownBy(() -> sender.send("recipient@example.com", "private-subject", "private-otp-123456"))
                    .isInstanceOf(EmailDeliveryException.class);
            assertThat(capture.list).hasSize(2);
            assertThat(capture.list.get(0).getLevel()).isEqualTo(Level.INFO);
            assertThat(capture.list.get(1).getLevel()).isEqualTo(Level.ERROR);
            var names = capture.list.stream().map(e -> e.getKeyValuePairs().stream()
                    .filter(kv -> kv.key.equals("event")).findFirst().orElseThrow().value).toList();
            assertThat(names).containsExactly("SMTP_SUBMISSION_SUCCEEDED", "SMTP_SUBMISSION_FAILED");
            for (ILoggingEvent event : capture.list) {
                assertThat(event.getThrowableProxy()).isNull();
                assertThat(event.getFormattedMessage() + event.getKeyValuePairs().stream()
                        .map(kv -> kv.key + "=" + kv.value).collect(Collectors.joining(",")))
                        .doesNotContain("recipient@example.com", "sender@example.com", "private-subject",
                                "private-otp-123456", "private-provider-password");
            }
        } finally {
            logger.detachAppender(capture);
            capture.stop();
            logger.setLevel(previous);
        }
    }
}

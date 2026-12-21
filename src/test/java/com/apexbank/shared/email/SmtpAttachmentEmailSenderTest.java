package com.apexbank.shared.email;

import static org.assertj.core.api.Assertions.assertThat;

import com.apexbank.shared.email.AttachmentEmailSender.Outcome;
import jakarta.mail.internet.MimeMessage;
import java.net.SocketTimeoutException;
import java.util.Map;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

class SmtpAttachmentEmailSenderTest {
    @Test
    void distinguishesExplicitSmtpRejectionsFromUnconfirmedSubmission() {
        var transport = new FixtureSender();
        var sender = new SmtpAttachmentEmailSender(transport, "bank@example.test", true);
        transport.failure = new SMTPSendFailedException(".", 451, "synthetic temporary rejection", null, null, null, null);
        assertThat(send(sender)).isEqualTo(Outcome.RETRYABLE_REJECTION);
        transport.failure = new SMTPSendFailedException(".", 550, "synthetic permanent rejection", null, null, null, null);
        assertThat(send(sender)).isEqualTo(Outcome.REJECTED);
        transport.failure = new SocketTimeoutException("synthetic missing acknowledgment");
        assertThat(send(sender)).isEqualTo(Outcome.AMBIGUOUS);
        transport.failure = null;
        assertThat(send(sender)).isEqualTo(Outcome.ACCEPTED);
        assertThat(transport.calls).isEqualTo(4);
    }

    @Test
    void disablesExternalOrNonLocalMailAndRejectsUnexpectedAttachmentMetadata() {
        var transport = new FixtureSender();
        var sender = new SmtpAttachmentEmailSender(transport, "bank@example.test", true);
        assertThat(sender.available()).isTrue();
        assertThat(sender.send("customer@example.test", "wrong.pdf", "application/pdf", new byte[] {1})).isEqualTo(Outcome.REJECTED);
        assertThat(new SmtpAttachmentEmailSender(transport, "bank@example.test", false).available()).isFalse();
        transport.setHost("provider.example.test");
        assertThat(sender.available()).isFalse();
        assertThat(send(sender)).isEqualTo(Outcome.RETRYABLE_REJECTION);
        assertThat(transport.calls).isZero();
    }

    private static Outcome send(AttachmentEmailSender sender) {
        return sender.send("customer@example.test", "apex-bank-statement.csv", "text/csv", new byte[] {1});
    }

    private static final class FixtureSender extends JavaMailSenderImpl {
        Exception failure;
        int calls;

        FixtureSender() {
            setHost("127.0.0.1");
            setPort(1025);
            setProtocol("smtp");
            for (String timeout : new String[] {"connectiontimeout", "timeout", "writetimeout"}) {
                getJavaMailProperties().setProperty("mail.smtp." + timeout, "3000");
            }
        }

        @Override
        public void send(MimeMessage... messages) {
            calls++;
            if (failure != null) {
                throw new MailSendException(Map.of(messages[0], failure));
            }
        }
    }
}

package com.apexbank.shared.email;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(OutputCaptureExtension.class)
class SmtpEmailSenderTest {

    private static final String SENDER =
            "no-reply@apexbank.example";

    private static final String RECIPIENT =
            "customer@example.com";

    private static final String SUBJECT =
            "Account notification";

    private static final String BODY =
            "This is a test email.";

    private final JavaMailSender javaMailSender =
            mock(JavaMailSender.class);

    private final EmailProperties emailProperties =
            new EmailProperties(SENDER);

    private final EmailSender emailSender =
            new SmtpEmailSender(javaMailSender, emailProperties);

    @Test
    void sendsPlainTextEmailWithConfiguredSender() {
        assertThatCode(() -> emailSender.send(
                RECIPIENT, SUBJECT, BODY
        )).doesNotThrowAnyException();

        ArgumentCaptor<SimpleMailMessage> captor =
                ArgumentCaptor.forClass(SimpleMailMessage.class);

        verify(javaMailSender).send(captor.capture());

        SimpleMailMessage message = captor.getValue();

        assertThat(message.getFrom()).isEqualTo(SENDER);
        assertThat(message.getTo()).containsExactly(RECIPIENT);
        assertThat(message.getSubject()).isEqualTo(SUBJECT);
        assertThat(message.getText()).isEqualTo(BODY);
    }

    @Test
    void rejectsInvalidRecipients() {
        String[] invalidRecipients = {
                null,
                "",
                "   ",
                "invalid-email",
                "customer@",
                "@example.com",
                "customer@example.com, other@example.com",
                "Customer <customer@example.com>",
                "group:customer@example.com;",
                "customer@example.com\r\nBcc: other@example.com",
                "customer@example.com\n",
                "customer@example.com\r"
        };

        for (String recipient : invalidRecipients) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> emailSender.send(
                            recipient, SUBJECT, BODY
                    ))
                    .withMessage("Invalid email recipient.");
        }

        verifyNoInteractions(javaMailSender);
    }

    @Test
    void rejectsInvalidSubjects() {
        String[] invalidSubjects = {
                null,
                "",
                "   ",
                "Notification\r\nBcc: other@example.com",
                "Notification\nInjected header",
                "Notification\rInjected header",
                "Notification\u0000"
        };

        for (String subject : invalidSubjects) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> emailSender.send(
                            RECIPIENT, subject, BODY
                    ))
                    .withMessage("Invalid email subject.");
        }

        verifyNoInteractions(javaMailSender);
    }

    @Test
    void rejectsInvalidBodies() {
        for (String body : new String[]{null, "", "   "}) {
            assertThatIllegalArgumentException()
                    .isThrownBy(() -> emailSender.send(
                            RECIPIENT, SUBJECT, body
                    ))
                    .withMessage("Invalid email body.");
        }

        verifyNoInteractions(javaMailSender);
    }

    @Test
    void preservesMultilineBodyWithoutLoggingSensitiveData(
            CapturedOutput output
    ) {
        String body = """
                Your verification code is 834291.

                Do not share this code with anyone.
                """;

        emailSender.send(RECIPIENT, SUBJECT, body);

        ArgumentCaptor<SimpleMailMessage> captor =
                ArgumentCaptor.forClass(SimpleMailMessage.class);

        verify(javaMailSender).send(captor.capture());

        assertThat(captor.getValue().getText())
                .isEqualTo(body);

        assertThat(output.getAll())
                .doesNotContain(
                        RECIPIENT,
                        body,
                        "834291"
                );
    }

    @Test
    void handlesProviderDeliveryFailure(CapturedOutput output) {
        assertSanitizedDeliveryFailure(
                new MailSendException(
                        "Delivery failed for " + RECIPIENT
                                + ": verification code 834291"
                ),
                output
        );
    }

    @Test
    void handlesProviderAuthenticationFailure(
            CapturedOutput output
    ) {
        assertSanitizedDeliveryFailure(
                new MailAuthenticationException(
                        "Authentication failed: smtp-secret-password"
                ),
                output
        );
    }

    private void assertSanitizedDeliveryFailure(
            MailException providerException,
            CapturedOutput output
    ) {
        doThrow(providerException)
                .when(javaMailSender)
                .send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> emailSender.send(
                RECIPIENT, SUBJECT, BODY
        ))
                .isExactlyInstanceOf(EmailDeliveryException.class)
                .hasMessage("Email submission failed.")
                .hasNoCause();

        verify(javaMailSender)
                .send(any(SimpleMailMessage.class));

        assertThat(output.getAll())
                .doesNotContain(
                        RECIPIENT,
                        BODY,
                        "834291",
                        "smtp-secret-password",
                        providerException.getMessage()
                );
    }
}
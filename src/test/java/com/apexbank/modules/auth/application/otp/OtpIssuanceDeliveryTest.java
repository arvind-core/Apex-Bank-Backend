package com.apexbank.modules.auth.application.otp;

import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.email.EmailSender;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OtpIssuanceDeliveryTest {

    private static final String EMAIL =
            "customer@example.com";

    private static final String CODE = "004729";

    private static final Instant EXPIRY =
            Instant.parse("2026-12-07T10:05:00Z");

    private static final String SUBJECT =
            "Apex Bank verification code";

    private static final String BODY =
            "Your Apex Bank verification code is: "
                    + CODE
                    + "\n\nDo not share this code with anyone.";

    private final OtpActiveCache activeCache =
            mock(OtpActiveCache.class);

    private final EmailSender emailSender =
            mock(EmailSender.class);

    private final OtpIssuanceDelivery delivery =
            new OtpIssuanceDelivery(
                    activeCache,
                    emailSender
            );

    @Test
    void publishesCacheBeforeSubmittingEmail() {

        var snapshot = mock(
                OtpActiveCache.Snapshot.class
        );

        var issued = realChallenge();

        assertThat(delivery.complete(issued, snapshot))
                .isSameAs(issued);

        var order = inOrder(activeCache, emailSender);

        order.verify(activeCache).publish(snapshot);

        order.verify(emailSender).send(
                EMAIL,
                SUBJECT,
                BODY
        );

        order.verifyNoMoreInteractions();
    }

    @Test
    void reusedChallengeDoesNotPublishOrDeliver() {

        var issued = new OtpChallengeIssuer.IssuedChallenge(
                UUID.randomUUID(),
                EXPIRY,
                null,
                false
        );

        assertThat(delivery.complete(issued, null))
                .isSameAs(issued);

        verifyNoInteractions(
                activeCache,
                emailSender
        );
    }

    @Test
    void syntheticChallengePublishesWithoutEmail() {

        var snapshot = mock(
                OtpActiveCache.Snapshot.class
        );

        var issued = new OtpChallengeIssuer.IssuedChallenge(
                UUID.randomUUID(),
                EXPIRY,
                null,
                true
        );

        assertThat(delivery.complete(issued, snapshot))
                .isSameAs(issued);

        verify(activeCache).publish(snapshot);

        verifyNoInteractions(emailSender);
    }

    @Test
    void emailFailurePropagatesAfterCachePublication() {

        var snapshot = mock(
                OtpActiveCache.Snapshot.class
        );

        var issued = realChallenge();

        var failure = new EmailDeliveryException();

        doThrow(failure)
                .when(emailSender)
                .send(EMAIL, SUBJECT, BODY);

        assertThatThrownBy(() ->
                delivery.complete(issued, snapshot)
        ).isSameAs(failure);

        var order = inOrder(activeCache, emailSender);

        order.verify(activeCache).publish(snapshot);

        order.verify(emailSender).send(
                EMAIL,
                SUBJECT,
                BODY
        );

        order.verifyNoMoreInteractions();
    }

    @Test
    void rejectsExecutionInsideActiveTransaction() {

        TransactionSynchronizationManager
                .setActualTransactionActive(true);

        try {

            assertThatThrownBy(() ->
                    delivery.complete(
                            realChallenge(),
                            null
                    )
            )
                    .isInstanceOf(
                            IllegalTransactionStateException.class
                    )
                    .hasMessage(
                            "OTP issuance requires a standalone transaction"
                    );

            verifyNoInteractions(
                    activeCache,
                    emailSender
            );

        } finally {

            TransactionSynchronizationManager
                    .setActualTransactionActive(false);
        }
    }

    @Test
    void rejectsActiveTransactionSynchronization() {

        TransactionSynchronizationManager
                .initSynchronization();

        try {

            assertThatThrownBy(() ->
                    delivery.complete(
                            realChallenge(),
                            null
                    )
            )
                    .isInstanceOf(
                            IllegalTransactionStateException.class
                    )
                    .hasMessage(
                            "OTP issuance requires a standalone transaction"
                    );

            verifyNoInteractions(
                    activeCache,
                    emailSender
            );

        } finally {

            TransactionSynchronizationManager
                    .clearSynchronization();
        }
    }

    private static OtpChallengeIssuer.IssuedChallenge
    realChallenge() {

        return new OtpChallengeIssuer.IssuedChallenge(
                UUID.randomUUID(),
                EXPIRY,
                new OtpChallengeIssuer.Delivery(
                        EMAIL,
                        CODE
                ),
                true
        );
    }
}
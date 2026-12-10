package com.apexbank.modules.auth.application.otp;

import com.apexbank.shared.email.EmailSender;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
class OtpIssuanceDelivery {

    private final OtpActiveCache activeCache;

    private final EmailSender emailSender;

    OtpIssuanceDelivery(
            OtpActiveCache activeCache,
            EmailSender emailSender
    ) {
        this.activeCache = activeCache;
        this.emailSender = emailSender;
    }

    OtpChallengeIssuer.IssuedChallenge complete(
            OtpChallengeIssuer.IssuedChallenge issued,
            OtpActiveCache.Snapshot snapshot
    ) {
        return complete(issued, snapshot, () -> { });
    }

    OtpChallengeIssuer.IssuedChallenge complete(
            OtpChallengeIssuer.IssuedChallenge issued,
            OtpActiveCache.Snapshot snapshot,
            Runnable beforeEmail
    ) {
        requireStandaloneTransaction();

        if (snapshot != null) {

            activeCache.publish(snapshot);
        }

        OtpChallengeIssuer.Delivery delivery =
                issued.delivery();

        if (delivery == null) {

            return issued;
        }

        beforeEmail.run();
        requireStandaloneTransaction();

        emailSender.send(
                delivery.targetEmail(),
                "Apex Bank verification code",
                "Your Apex Bank verification code is: "
                        + delivery.code()
                        + "\n\nDo not share this code with anyone."
        );

        return issued;
    }

    private static void requireStandaloneTransaction() {

        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {

            throw new IllegalTransactionStateException(
                    "OTP issuance requires a standalone transaction"
            );
        }
    }
}
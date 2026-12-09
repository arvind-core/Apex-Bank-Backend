package com.apexbank.modules.auth.application.recovery.delivery;

import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository.Claim;
import com.apexbank.shared.email.EmailDeliveryException;
import com.apexbank.shared.email.EmailSender;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class RecoveredLoginIdDelivery {
    private static final int BATCH_SIZE = 10;
    private static final Duration LEASE = Duration.ofSeconds(45);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(10);
    private final RecoveredLoginIdDeliveryRepository intents;
    private final UserAccountRepository accounts;
    private final AuthenticationEmailResolver emails;
    private final EmailSender sender;
    private final Clock clock;
    private final TransactionTemplate transaction;

    RecoveredLoginIdDelivery(RecoveredLoginIdDeliveryRepository intents, UserAccountRepository accounts,
                             AuthenticationEmailResolver emails, EmailSender sender, Clock clock,
                             PlatformTransactionManager transactions) {
        this.intents = intents;
        this.accounts = accounts;
        this.emails = emails;
        this.sender = sender;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(UUID challengeId, UUID ownerId, long revision, Instant now, Instant expiresAt) {
        intents.insert(challengeId, ownerId, revision, now, expiresAt);
    }

    public int processBatch() {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalTransactionStateException("Recovery email processing requires a standalone invocation");
        }
        int processed = 0;
        while (processed < BATCH_SIZE) {
            Instant now = clock.instant();
            var claimed = transaction.execute(status -> intents.claim(now, now.plus(LEASE)));
            if (claimed.isEmpty()) {
                break;
            }
            deliver(claimed.orElseThrow());
            processed++;
        }
        return processed;
    }

    private void deliver(Claim claim) {
        Message message = transaction.execute(status -> prepare(claim));
        // The row and account locks have been released before SMTP. Keep the
        // time between the final authority check and SMTP submission short.
        Instant retryAt = null;
        String outcome = "SUPPRESSED";
        if (message != null) {
            try {
                sender.send(message.recipient(), "Recover your Apex Bank User ID",
                        "Your Apex Bank User ID is: " + message.loginId());
                outcome = "SUBMITTED";
            } catch (EmailDeliveryException unavailable) {
                retryAt = clock.instant().plus(RETRY_DELAY);
                outcome = "FAILED";
            }
        }
        Instant now = clock.instant();
        Instant retry = retryAt;
        if (Boolean.TRUE.equals(transaction.execute(status -> intents.finish(claim, now, retry)))) {
            log.atInfo().addKeyValue("event", "RECOVERED_LOGIN_ID_EMAIL_PROCESSED")
                    .addKeyValue("operation", "RECOVERY_EMAIL").addKeyValue("outcome", outcome)
                    .log("Recovered login ID email intent processed");
        }
    }

    private Message prepare(Claim claim) {
        var owner = accounts.findByIdForUpdate(claim.ownerId()).orElse(null);
        if (owner == null || owner.getRole() != UserRole.CUSTOMER || owner.getAuthRevision() != claim.revision()) {
            return null;
        }
        String email = emails.resolve(owner).orElse(null);
        return email != null && intents.isCurrent(claim, clock.instant())
                ? new Message(email, owner.getLoginId()) : null;
    }

    private record Message(String recipient, String loginId) {
        @Override public String toString() { return "RecoveryEmail[REDACTED]"; }
    }
}
